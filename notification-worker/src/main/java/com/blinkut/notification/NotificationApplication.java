package com.blinkut.notification;

import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

@SpringBootApplication
public class NotificationApplication {
    public static void main(String[] args) throws Exception {
        if (args.length == 0 || !"replay".equals(args[0])) {
            SpringApplication.run(NotificationApplication.class, args);
            return;
        }
        if (args.length < 2 || args.length > 3) throw new IllegalArgumentException("replay <id> [corrected.json]");
        long id = Long.parseLong(args[1]);
        byte[] corrected = args.length == 3 ? Files.readAllBytes(Path.of(args[2])) : null;
        // Operator-only process. Opens neither an HTTP port nor a Kafka consumer.
        try (var app = new SpringApplicationBuilder(NotificationApplication.class)
                .profiles("replay").web(WebApplicationType.NONE).run()) {
            var result = app.getBean(NotificationStore.class).replay(id, corrected);
            System.out.println("dead_letter_id=" + id + " result=" + result);
        }
    }
}
