"""Railway evaluation. One gateway/data replica, one writes replica and one reads replica."""
import base64
import hmac
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import time
import yaml
try:
    import psycopg2 as pg
except ImportError:
    import psycopg as pg

os.umask(0o077)
role = os.environ['BLINKUT_ROLE']
master = os.environ.pop('BLINKUT_SECRET').encode()
if len(master) < 32:
    raise ValueError("BLINKUT_SECRET must be a random secret of at least 32 bytes")
cfg = yaml.safe_load(Path('compose.check.yaml').read_text())['services']
data = Path(os.getenv('LAB_DATA', '/data'))
data.mkdir(exist_ok=True)
local = '127.0.0.1'
core = os.getenv('CORE_HOST', 'blinkut-backend.railway.internal')
writes = os.getenv('WRITE_HOST', 'blinkut-write.railway.internal')
reads = os.getenv('READ_HOST', 'blinkut-read.railway.internal')
kafka = Path(os.getenv('KAFKA_HOME', '/opt/kafka')) / 'bin'
children = []

def key(purpose):
    return base64.b64encode(hmac.digest(master, purpose.encode(), 'sha256')).decode()

def start(cmd, **env):
    children.append(subprocess.Popen(cmd, env={**os.environ, **env}))

def check():
    for p in children:
        if p.poll() is not None:
            raise RuntimeError(f'{p.args[0]} stopped with {p.returncode}')

def wait(host, port):
    for _ in range(240):
        check()
        try:
            with socket.create_connection((host, port), 2):
                return
        except OSError:
            time.sleep(1)
    raise TimeoutError(f'{host}:{port}')

def database():
    directory = data/'pg'
    if not (directory/'PG_VERSION').exists():
        subprocess.run(['initdb','-D',directory,'-U','postgres','--auth-local=trust',
                        '--auth-host=scram-sha-256','--no-locale','-E','UTF8',
                        '--pwfile=/dev/stdin'], input=key('postgres')+'\n',text=True,check=True)
    # All network connections require password authentication.
    (directory/'pg_hba.conf').write_text('local all all reject\nhost all all all scram-sha-256\n')
    start(['postgres','-D',directory,'-h','*','-k','',*cfg['db']['command'][1:],
           '-c','max_wal_size=96MB','-c','min_wal_size=32MB','-c','log_min_error_statement=panic'])
    for _ in range(120):
        check()
        try:
            conn=pg.connect(host=local, password=key('postgres'), user='postgres', dbname='postgres')
            break
        except pg.OperationalError:
            time.sleep(.5)
    else:
        raise TimeoutError('PostgreSQL startup')
    conn.autocommit=True
    with conn.cursor() as cur:
        for line in Path('check-databases.sql').read_text().splitlines():
            if not line or line.startswith('--'):
                continue
            if line.startswith('CREATE '):
                name=line.split()[2]
                user=line.startswith('CREATE USER')
                cur.execute('SELECT 1 FROM pg_roles WHERE rolname=%s' if user else
                            'SELECT 1 FROM pg_database WHERE datname=%s', (name,))
                exists=bool(cur.fetchone())
                if user:
                    if name not in ('inventory','catalog','notifications','checkout'):
                        raise ValueError('Unknown role')
                    cur.execute(('ALTER' if exists else 'CREATE')+' USER '+name+' PASSWORD %s',
                                (key('db:'+name),))
                    continue
                if exists:
                    continue
            cur.execute(line)
    conn.close()

def broker():
    opts=cfg['kafka']['environment']
    props={k[6:].lower().replace('_','.'):str(v) for k,v in opts.items()
           if k.startswith('KAFKA_') and k!='KAFKA_HEAP_OPTS'}
    props.update({'listeners':'PLAINTEXT://:9092,LOCAL://127.0.0.1:19092,CONTROLLER://127.0.0.1:9093',
                  'advertised.listeners':'PLAINTEXT://'+core+':9092,LOCAL://127.0.0.1:19092',
                  'listener.security.protocol.map':'PLAINTEXT:PLAINTEXT,LOCAL:PLAINTEXT,CONTROLLER:PLAINTEXT',
                  'inter.broker.listener.name':'LOCAL',
                  'controller.quorum.voters':'1@127.0.0.1:9093',
                  'log.dirs':str(data/'broker'),'log.segment.bytes':'8388608',
                  'log.cleaner.dedupe.buffer.size':'8388608',
                  'log.index.size.max.bytes':'65536','offsets.topic.segment.bytes':'8388608',
                  'log.retention.hours':'24','num.io.threads':'3','num.network.threads':'2'})
    conf=data/'kraft.properties'
    conf.write_text(''.join(f'{k}={v}\n' for k,v in props.items()))
    os.environ['KAFKA_JVM_PERFORMANCE_OPTS']='-server'
    os.environ['KAFKA_HEAP_OPTS']='-Xms64m -Xmx192m -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -XX:+UseSerialGC'
    if not (data/'broker/meta.properties').exists():
        subprocess.run([kafka/'kafka-storage.sh','format','-t',opts['CLUSTER_ID'],'-c',conf],check=True)
    start([kafka/'kafka-server-start.sh',conf])
    wait(local,19092)
    topics=cfg['topics']['command'][0].replace('$$','$').replace('/opt/kafka/bin',str(kafka))
    topics=topics.replace('kafka:9092',local+':19092').replace('--partitions 12','--partitions 3')
    topics=topics.replace('604800000','86400000')
    subprocess.run(['bash','-ec',topics],check=True,timeout=150)

def redis(name,port):
    directory=data/name
    directory.mkdir(exist_ok=True)
    start([*cfg[name]['command'],'--port',str(port),'--bind',local,'--dir',directory])
    wait(local,port)

def spring(name):
    service=cfg[name]
    env={k:str(v) for k,v in service['environment'].items() if not k.endswith('_URL')}
    env.update(SERVER_ADDRESS='0.0.0.0',INVENTORY_JWT_SECRET_BASE64=key('jwt'),
               METRICS_SCRAPE_KEY=key('metrics'),SPRING_DATA_REDIS_HOST=local,
               SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE='5',SERVER_TOMCAT_THREADS_MAX='32',
               KAFKA_BOOTSTRAP_SERVERS=core+':9092',
               JAVA_TOOL_OPTIONS='-Xms32m -Xmx156m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:+ExitOnOutOfMemoryError')
    if name=='gateway':
        env.update(SERVER_PORT=os.getenv('PORT','8080'),SPRING_DATA_REDIS_PORT='6380',
                   INVENTORY_URL='http://'+writes+':8081',CHECKOUT_URL='http://'+writes+':8083',
                   CATALOG_URL='http://'+reads+':8082',NOTIFICATIONS_URL='http://'+reads+':8084',
                   FLASH_PRODUCTS='*',FLASH_RATE='100',FLASH_BURST='100')
    else:
        env.update(SPRING_DATASOURCE_URL='jdbc:postgresql://'+core+':5432/'+name,
                   SPRING_DATASOURCE_PASSWORD=key('db:'+name))
    if name in ('inventory','checkout'):
        env['INVENTORY_CHECKOUT_KEY']=key('internal')
    if name=='checkout':
        env.update(CHECKOUT_MOCK_CALLBACKS='true',CHECKOUT_PAYMENT_TIMEOUT='2m',
                   CHECKOUT_MOCK_DELAY='1s',CHECKOUT_INVENTORY_URL='http://127.0.0.1:8081')
    if name=='catalog':
        env['CATALOG_JWT_SECRET_BASE64']=key('jwt')
    jar=Path(service['build']['context']).name+'.jar'
    start(['java','-jar',jar],**env)

def run():
    if role=='gateway':
        database()
        redis('admission',6380)
        broker()
        spring('gateway')
    elif role in ('write','read'):
        wait(core,5432)
        wait(core,9092)
        if role=='read':
            redis('cache',6379)
            spring('catalog')
            spring('notifications')
        else:
            spring('inventory')
            spring('checkout')
    else:
        raise ValueError('BLINKUT_ROLE must be gateway, read or write')
    while True:
        check()
        time.sleep(1)

def stop(*_):
    raise SystemExit(0)

signal.signal(signal.SIGTERM,stop)
try:
    run()
finally:
    for proc in reversed(children):
        if proc.poll() is None:
            proc.terminate()
    for proc in children:
        try:
            proc.wait(8)
        except subprocess.TimeoutExpired:
            proc.kill()
