package com.sahaaya.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.servers.Server;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class OpenApiConfiguration {
    @Bean
    public OpenAPI sahaayaOpenAPI() {
        return new OpenAPI()
                .info(new Info()
                        .title("Sahaaya — Intelligent Omnichannel Fulfilment Engine")
                        .description("AI-assisted event-driven inventory reservation and intelligent fulfilment for retail flash sales. " +
                                "Supports atomic multi-SKU reservations, durable checkout with payment reconciliation, " +
                                "quantity-aware allocation optimization and distributed idempotency.")
                        .version("0.1.0"))
                .servers(List.of(new Server().url("http://localhost:8080").description("NGINX Load Balancer")));
    }
}
