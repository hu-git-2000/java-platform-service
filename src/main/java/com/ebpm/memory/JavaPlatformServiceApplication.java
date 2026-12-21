package com.ebpm.memory;

import com.ebpm.memory.config.EbpmProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(EbpmProperties.class)
public class JavaPlatformServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(JavaPlatformServiceApplication.class, args);
    }

}
