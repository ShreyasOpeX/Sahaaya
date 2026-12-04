package com.sahaaya.idempotency;

public record StoredResponse(int status, byte[] body, String contentType, String location) {}
