package com.tomato.live;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;

@SpringBootApplication
@EnableScheduling
@OpenAPIDefinition(info=@Info(title="Tomato Live API",version="1.0",description="Dispatch, capacity-safe rider offers, payment and tracking"))
@SecurityScheme(name="bearerAuth",type=SecuritySchemeType.HTTP,scheme="bearer",bearerFormat="JWT")
public class TomatoApplication {
    public static void main(String[] args) { SpringApplication.run(TomatoApplication.class,args); }
}
