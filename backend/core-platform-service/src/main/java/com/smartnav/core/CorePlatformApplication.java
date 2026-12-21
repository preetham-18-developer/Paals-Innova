package com.smartnav.core;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class CorePlatformApplication {

    public static void main(String[] args) {
        SpringApplication.run(CorePlatformApplication.class, args);
    }
}
