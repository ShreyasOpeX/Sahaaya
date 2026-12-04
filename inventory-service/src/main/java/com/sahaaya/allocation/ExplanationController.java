package com.sahaaya.allocation;

import java.util.UUID;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
class ExplanationController {
    private final JdbcTemplate jdbc;
    ExplanationController(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    @GetMapping(value="/orders/{id}/allocation/explanation",produces=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> explain(@PathVariable UUID id) {
        var rows=jdbc.queryForList("SELECT allocation_decision::text FROM customer_order WHERE id=?",String.class,id);
        if(rows.isEmpty()) return ResponseEntity.status(404).body("{\"code\":\"ORDER_NOT_FOUND\"}");
        if(rows.getFirst()==null) return ResponseEntity.status(409).body("{\"code\":\"ALLOCATION_UNAVAILABLE\"}");
        return ResponseEntity.ok(rows.getFirst());
    }
}
