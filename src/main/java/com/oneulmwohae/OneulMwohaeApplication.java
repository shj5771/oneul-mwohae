package com.oneulmwohae;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class OneulMwohaeApplication {

    public static void main(String[] args) {
        SpringApplication.run(OneulMwohaeApplication.class, args);
    }
}
