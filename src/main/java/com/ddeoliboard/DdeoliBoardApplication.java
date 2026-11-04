package com.ddeoliboard;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class DdeoliBoardApplication {

    public static void main(String[] args) {
        SpringApplication.run(DdeoliBoardApplication.class, args);
    }
}
