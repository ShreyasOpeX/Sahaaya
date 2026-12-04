package com.sahaaya;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Positive;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS)
class FoundationIT {

    @Container
    static final PostgreSQLContainer<?> database = new PostgreSQLContainer<>("postgres:16.13-bookworm");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", database::getJdbcUrl);
        properties.add("spring.datasource.username", database::getUsername);
        properties.add("spring.datasource.password", database::getPassword);
    }

    @Test
    void contextInitializesJdbcFlywayAndValidation(@Autowired JdbcTemplate jdbc,
            @Autowired Flyway flyway, @Autowired Validator validator) {
        int version = jdbc.queryForObject("SHOW server_version_num", Integer.class);
        assertThat(version / 10000).isEqualTo(16);
        assertThat(jdbc.queryForObject("SHOW timezone", String.class)).isEqualTo("UTC");
        assertThat(jdbc.queryForObject("SELECT to_regclass('flyway_schema_history')::text", String.class))
                .isEqualTo("flyway_schema_history");
        assertThat(flyway.info().pending()).isEmpty();
        record Sample(@Positive int value) {}
        assertThat(validator.validate(new Sample(0))).hasSize(1);
    }

    @Test
    void exposesHealthAndProbes(@Autowired TestRestTemplate http) {
        for (String path : new String[] {"", "/liveness", "/readiness"}) {
            var response = http.getForEntity("/actuator/health" + path, JsonNode.class);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            var body = response.getBody();
            assertThat(body).isNotNull();
            assertThat(body.path("status").asText()).isEqualTo("UP");
            assertThat(body.has("components")).isFalse();
        }
        assertThat(http.getForEntity("/actuator/env", String.class).getStatusCode().value()).isEqualTo(404);
    }
}
