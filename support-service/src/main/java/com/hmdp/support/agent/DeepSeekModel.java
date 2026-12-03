package com.hmdp.support.agent;

import com.hmdp.support.common.*;
import com.hmdp.support.observability.ExecutionTrace;
import static com.hmdp.support.observability.ExecutionTrace.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@Component
public class DeepSeekModel implements LanguageModel {
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    private final URI endpoint;
    private final String key, model;
    private final Json json;
    public DeepSeekModel(@Value("${support.deepseek-url}") String base,@Value("${support.deepseek-key}") String key,
                        @Value("${support.deepseek-model}") String model,Json json) {
        URI uri=URI.create(base);
        if (!uri.getScheme().equals("https") || !uri.getHost().equals("api.deepseek.com") || uri.getUserInfo()!=null)
            throw new IllegalArgumentException("DeepSeek credentials can only be sent to the official HTTPS endpoint");
        endpoint=uri.resolve("/chat/completions"); this.key=key; this.model=model; this.json=json;
    }
    @Override public Reply propose(List<Map<String,Object>> messages,Map<String,Object> schema,Duration timeout) {
        long started=System.nanoTime();
        try {
            Reply reply=proposeChecked(messages,schema,timeout);
            emit(Event.MODEL,"select_evidence".equals(schema.get("name"))?Code.SELECT_EVIDENCE:Code.PROPOSE_STEP,
                (System.nanoTime()-started)/1_000_000,reply.inputTokens(),reply.outputTokens(),1);
            return reply;
        } catch(RuntimeException failure) {
            emit(Event.MODEL,ExecutionTrace.failure(failure),(System.nanoTime()-started)/1_000_000,-1,-1,1); throw failure;
        }
    }
    private Reply proposeChecked(List<Map<String,Object>> messages,Map<String,Object> schema,Duration timeout) {
        if (key.isBlank()) throw SupportException.unavailable("LLM_NOT_CONFIGURED","对话模型尚未配置");
        String functionName=Objects.toString(schema.get("name"),"");
        if(!Set.of("propose_step","select_evidence").contains(functionName)) throw new IllegalArgumentException("Unsupported structured function");
        var body=Map.of("model",model,"messages",messages,"thinking",Map.of("type","disabled"),
            "max_tokens",1800,"temperature",0,"tools",List.of(Map.of("type","function","function",schema)),
            "tool_choice",Map.of("type","function","function",Map.of("name",functionName)));
        if(timeout.isNegative() || timeout.isZero()) throw SupportException.unavailable("LLM_DEADLINE","对话处理时间预算已用尽");
        var request=HttpRequest.newBuilder(endpoint).timeout(timeout.compareTo(Duration.ofSeconds(35))>0?Duration.ofSeconds(35):timeout)
            .header("Authorization","Bearer "+key).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json.write(body))).build();
        try {
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()==401 || response.statusCode()==402)
                throw SupportException.unavailable("LLM_ACCOUNT_UNAVAILABLE","对话模型账户暂时不可用");
            if(response.statusCode()==429) throw SupportException.unavailable("LLM_RATE_LIMITED","对话模型当前繁忙");
            if(response.statusCode()!=200) throw SupportException.unavailable("LLM_HTTP_FAILURE","对话模型暂时不可用");
            var root=json.tree(response.body()); var choices=root.path("choices");
            if(choices.size()!=1) throw invalid();
            var choice=choices.get(0); var calls=choice.path("message").path("tool_calls");
            if(calls.size()!=1 || choice.path("finish_reason").asText().equals("length")) throw invalid();
            var function=calls.get(0).path("function");
            String arguments=function.path("arguments").asText();
            if(arguments.isBlank() || arguments.length()>18000) throw invalid();
            // Never retain reasoning_content or unchecked free-form model prose.
            return new Reply(function.path("name").asText(),arguments,root.path("model").asText(model),
                root.path("usage").path("prompt_tokens").asInt(),root.path("usage").path("completion_tokens").asInt());
        } catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw SupportException.unavailable("LLM_INTERRUPTED","对话处理已中断"); }
        catch(IOException error) { throw SupportException.unavailable("LLM_TIMEOUT","对话模型未及时返回，请稍后重试"); }
        catch(SupportException known) { throw known; }
        catch(RuntimeException malformed) { throw invalid(); }
    }
    private static SupportException invalid() { return SupportException.unavailable("LLM_INVALID_RESPONSE","对话模型返回格式不符合要求"); }
}
