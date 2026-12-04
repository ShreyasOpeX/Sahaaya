package com.sahaaya.payment;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.UUID;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sahaaya.checkout.saga.SagaWork;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class PaymentClient {
    public enum Outcome { PAID, DECLINED, REFUNDED, UNKNOWN, CONFLICT }
    public record Result(Outcome outcome, String reference) {}
    private record Command(long amount, String currency, UUID chargeKey) {}
    private record Receipt(UUID key, UUID chargeKey, long amount, String currency, String status, String reference) {}

    private final URI endpoint;
    private final HttpClient client;
    private final ObjectMapper json;
    private final Duration readTimeout;

    public PaymentClient(ObjectMapper json, @Value("${sahaaya.payment.url:http://localhost:8090}") URI endpoint,
            @Value("${sahaaya.payment.connect-timeout:500ms}") Duration connectTimeout,
            @Value("${sahaaya.payment.response-timeout:800ms}") Duration readTimeout) {
        this.endpoint = endpoint;
        this.json = json;
        this.readTimeout = readTimeout;
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(connectTimeout).build();
    }

    public Result exchange(SagaWork work, boolean refund, boolean reconcile) {
        UUID key = refund ? work.refundKey() : work.chargeKey();
        UUID original = refund ? work.chargeKey() : null;
        var uri = endpoint.resolve((refund ? "/refunds/" : "/charges/") + key);
        try {
            var builder = HttpRequest.newBuilder(uri).timeout(readTimeout);
            HttpResponse<byte[]> response = null;
            if (reconcile) response = send(builder.GET().build());
            // An unknown key can race a delayed original POST. Only retry the identical operation.
            if (response == null || response.statusCode() == 404) {
                var body = json.writeValueAsBytes(new Command(work.amount(), work.currency(), original));
                response = send(builder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build());
            }
            if (response.statusCode() == 409) return new Result(Outcome.CONFLICT, null);
            if (response.statusCode() != 200) return new Result(Outcome.UNKNOWN, null);
            var receipt = json.readValue(response.body(), Receipt.class);
            if (receipt == null || !key.equals(receipt.key()) || !java.util.Objects.equals(original, receipt.chargeKey())
                    || receipt.amount() != work.amount() || !work.currency().equals(receipt.currency())
                    || receipt.reference() == null || receipt.reference().isBlank()) return new Result(Outcome.UNKNOWN, null);
            if (refund && "REFUNDED".equals(receipt.status())) return new Result(Outcome.REFUNDED, receipt.reference());
            if (!refund && "PAID".equals(receipt.status())) return new Result(Outcome.PAID, receipt.reference());
            if (!refund && "DECLINED".equals(receipt.status())) return new Result(Outcome.DECLINED, receipt.reference());
        } catch (IOException ambiguous) {
            // A timeout, decoding failure or disconnect cannot establish what the provider committed.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return new Result(Outcome.UNKNOWN, null);
    }

    private HttpResponse<byte[]> send(HttpRequest request) throws IOException, InterruptedException {
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }
}
