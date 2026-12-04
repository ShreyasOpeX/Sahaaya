package com.sahaaya.reservation;

import java.net.http.*;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ProviderDurabilityIT extends CheckoutFixture {
    @Test
    void restartPreservesChargeAndRefundAndRejectsConflictingOperations() throws Exception {
        UUID charge = UUID.randomUUID(), refund = UUID.randomUUID();
        String pay = "{\"amount\":700,\"currency\":\"INR\"}";
        String reverse = "{\"amount\":700,\"currency\":\"INR\",\"chargeKey\":\"" + charge + "\"}";
        try (var client = HttpClient.newHttpClient()) {
            var charged = send(client,"charges/"+charge,pay);
            var refunded = send(client,"refunds/"+refund,reverse);
            assertThat(charged.statusCode()).isEqualTo(200);
            assertThat(refunded.statusCode()).isEqualTo(200);
            DockerClientFactory.instance().client().restartContainerCmd(provider.getContainerId()).exec();
            await().atMost(Duration.ofSeconds(20)).ignoreExceptions().until(() -> send(client,"health",null).statusCode()==200);
            assertThat(send(client,"charges/"+charge,pay).body()).isEqualTo(charged.body());
            assertThat(send(client,"charges/"+charge,null).body()).isEqualTo(charged.body());
            assertThat(send(client,"refunds/"+refund,reverse).body()).isEqualTo(refunded.body());
            assertThat(send(client,"refunds/"+refund,null).body()).isEqualTo(refunded.body());
            assertThat(send(client,"charges/"+charge,pay.replace("700","701")).statusCode()).isEqualTo(409);
            assertThat(send(client,"refunds/"+UUID.randomUUID(),reverse).statusCode()).isEqualTo(409);
            assertThat(send(client,"refunds/"+refund,reverse.replace(charge.toString(),UUID.randomUUID().toString()))
                    .statusCode()).isEqualTo(409);
            assertThat(send(client,"charges/"+UUID.randomUUID(),null).statusCode()).isEqualTo(404);
            providerCounts(1,0,1);
        }
    }

    private HttpResponse<String> send(HttpClient client,String path,String body) throws Exception {
        // Docker may reassign the published port on restart. Testcontainers caches its startup inspection.
        var ports = DockerClientFactory.instance().client().inspectContainerCmd(provider.getContainerId())
                .exec().getNetworkSettings().getPorts();
        var binding = ports.getBindings().get(com.github.dockerjava.api.model.ExposedPort.tcp(8090))[0];
        var uri = java.net.URI.create("http://" + provider.getHost() + ":" + binding.getHostPortSpec() + "/" + path);
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3));
        if (body != null) request.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
