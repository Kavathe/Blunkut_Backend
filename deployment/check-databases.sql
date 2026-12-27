-- Disposable isolated lab. Each Spring application's default local credentials match its own DB.
CREATE USER inventory PASSWORD 'inventory_local';
CREATE USER checkout PASSWORD 'checkout_local';
CREATE USER catalog PASSWORD 'catalog_local';
CREATE USER notifications PASSWORD 'notifications_local';
CREATE DATABASE inventory OWNER inventory;
CREATE DATABASE checkout OWNER checkout;
CREATE DATABASE catalog OWNER catalog;
CREATE DATABASE notifications OWNER notifications;
REVOKE CONNECT ON DATABASE inventory FROM PUBLIC;
REVOKE CONNECT ON DATABASE checkout FROM PUBLIC;
REVOKE CONNECT ON DATABASE catalog FROM PUBLIC;
REVOKE CONNECT ON DATABASE notifications FROM PUBLIC;
GRANT CONNECT ON DATABASE inventory TO inventory;
GRANT CONNECT ON DATABASE checkout TO checkout;
GRANT CONNECT ON DATABASE catalog TO catalog;
GRANT CONNECT ON DATABASE notifications TO notifications;
