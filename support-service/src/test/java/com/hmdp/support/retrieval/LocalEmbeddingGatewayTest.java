package com.hmdp.support.retrieval;

import com.hmdp.support.common.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import tools.jackson.databind.json.JsonMapper;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

class LocalEmbeddingGatewayTest {
    private final Json json=new Json(JsonMapper.builder().build());
    private HttpServer server;
    private LocalEmbeddingGateway gateway;
    private Object response;
    private int status;
    private final AtomicInteger calls=new AtomicInteger();
    @BeforeEach void start() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            assertThat(exchange.getProtocol()).isEqualTo("HTTP/1.1");
            assertThat(exchange.getRequestHeaders().getFirst("Upgrade")).isNull();
            var body=json.tree(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            assertThat(body.isObject()).isTrue();
            byte[] encoded=json.write(response).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(status,encoded.length);
            exchange.getResponseBody().write(encoded); exchange.close();
        });
        server.start();
        gateway=new LocalEmbeddingGateway("http://127.0.0.1:"+server.getAddress().getPort(),"test-only-internal-token-long-enough",json);
        status=200;
    }
    @AfterEach void stop() { server.stop(0); }
    private Map<String,Object> validEmbedding(List<?> vector) {
        return Map.of("model","BAAI/bge-small-zh-v1.5","dimensions",512,"normalized",true,
            "revision","a".repeat(40),"weights_sha256","b".repeat(64),"pipeline_version","test-pipeline",
            "data",List.of(Map.of("index",0,"embedding",vector)));
    }
    @Test void validatesRealJsonContractAndDisablesUnsupportedUpgrade() {
        List<Double> values=new ArrayList<>(Collections.nCopies(512,0.0)); values.set(0,1.0); response=validEmbedding(values);
        var result=gateway.embed(List.of("预约"),EmbeddingGateway.InputType.QUERY);
        assertThat(result.vectors().getFirst()).hasSize(512); assertThat(calls).hasValue(1);
    }
    @Test void numericStringsAreNotAcceptedAsVectors() {
        List<Object> values=new ArrayList<>(Collections.nCopies(512,0.0)); values.set(0,1.0); values.set(1,"bad"); response=validEmbedding(values);
        assertThatThrownBy(() -> gateway.embed(List.of("预约"),EmbeddingGateway.InputType.QUERY))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("INVALID_MODEL_RESPONSE");
    }
    @Test void zeroVectorCannotEnterIndex() {
        response=validEmbedding(Collections.nCopies(512,0.0));
        assertThatThrownBy(() -> gateway.embed(List.of("预约"),EmbeddingGateway.InputType.QUERY)).isInstanceOf(SupportException.class);
    }
    @Test void pythonCodePointOffsetsAreConvertedToJavaUtf16() {
        response=Map.of("chunks",List.of(Map.of("index",0,"start_char",0,"end_char",3,"text","📌预约")));
        var result=gateway.chunks("📌预约");
        assertThat(result.getFirst().endChar()).isEqualTo(4);
        assertThat(result.getFirst().text()).isEqualTo("📌预约");
    }
    @Test void missingEndOfSourceCannotPassChunkValidation() {
        response=Map.of("chunks",List.of(Map.of("index",0,"start_char",0,"end_char",2,"text","预约")));
        assertThatThrownBy(() -> gateway.chunks("预约。但节假日除外。"))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("INVALID_MODEL_RESPONSE");
    }
    @Test void transientFailuresHaveBoundedReadRetries() {
        status=503; response=Map.of("detail","MODEL_BUSY");
        assertThatThrownBy(() -> gateway.embed(List.of("预约"),EmbeddingGateway.InputType.QUERY)).isInstanceOf(SupportException.class);
        assertThat(calls).hasValue(2);
    }
    @Test void schemaFailureIsNotMisreportedAsUsersQuestionTooLong() {
        status=422; response=Map.of("detail",List.of(Map.of("type","missing","loc",List.of("body"))));
        assertThatThrownBy(() -> gateway.chunks("预约"))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("MODEL_PROTOCOL_MISMATCH");
        assertThat(calls).hasValue(1);
    }
    @Test void oversizedModelInputIsReportedWithoutRetry() {
        status=422; response=Map.of("detail",Map.of("code","INPUT_TOO_LONG"));
        assertThatThrownBy(() -> gateway.embed(List.of("预约"),EmbeddingGateway.InputType.QUERY))
            .isInstanceOf(SupportException.class).extracting("code").isEqualTo("MODEL_INPUT_TOO_LONG");
        assertThat(calls).hasValue(1);
    }
}
