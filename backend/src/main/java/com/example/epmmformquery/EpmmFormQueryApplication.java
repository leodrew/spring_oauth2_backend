package com.example.epmmformquery;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

import com.example.epmmformquery.canary.CanaryProperties;

@SpringBootApplication
@EnableConfigurationProperties(CanaryProperties.class)
public class EpmmFormQueryApplication {
    public static void main(String[] args) {
        SpringApplication.run(EpmmFormQueryApplication.class, args);
    }
}
