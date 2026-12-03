package com.hmdp.support.business;

import com.hmdp.support.agent.AgentPlan;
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
public class HttpBusinessGateway implements BusinessGateway {
    private final HttpClient client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final URI base;
    private final String token;
    private final Json json;
    public HttpBusinessGateway(@Value("${support.business-url}") String base,@Value("${support.business-token:}") String token,Json json) {
        this.base=URI.create(base); this.token=token; this.json=json;
        if(!Set.of("http","https").contains(this.base.getScheme()) || this.base.getHost()==null || this.base.getUserInfo()!=null) throw new IllegalArgumentException("Invalid business endpoint");
    }
    @Override public ReadResult read(String owner,AgentPlan.ReadTool tool,String id) {
        long started=System.nanoTime();
        try {
            ReadResult result=readChecked(owner,tool,id);
            emit(Event.READ_TOOL,Code.valueOf(tool.name()),(System.nanoTime()-started)/1_000_000,-1,-1,result.items().size()); return result;
        } catch(RuntimeException failure) {
            emit(Event.READ_TOOL,ExecutionTrace.failure(failure),(System.nanoTime()-started)/1_000_000,-1,-1,0); throw failure;
        }
    }
    private ReadResult readChecked(String owner,AgentPlan.ReadTool tool,String id) {
        if(tool==AgentPlan.ReadTool.NONE) throw new IllegalArgumentException("Missing read tool");
        if(tool!=AgentPlan.ReadTool.LIST_MY_ORDERS && (id==null || !id.matches("[1-9][0-9]{0,18}"))) throw new IllegalArgumentException("Invalid business id");
        String path=switch(tool) {
            case GET_ORDER -> "/orders/"+id; case GET_VOUCHER -> "/vouchers/"+id; case GET_SHOP -> "/shops/"+id;
            case LIST_VOUCHERS -> "/shops/"+id+"/vouchers"; case LIST_MY_ORDERS -> "/orders"; default -> throw new IllegalArgumentException();
        };
        String response=send(owner,path,null,true).orElseThrow(() -> new SupportException("BUSINESS_ITEM_NOT_FOUND","未找到本人订单或对应券、门店",404));
        boolean list=tool==AgentPlan.ReadTool.LIST_MY_ORDERS || tool==AgentPlan.ReadTool.LIST_VOUCHERS;
        try {
            var node=json.tree(response); List<Map<String,Object>> items=new ArrayList<>();
            if(list) { if(!node.isArray() || node.size()>30) throw invalid(); for(var item:node) items.add(object(item.toString())); }
            else items.add(object(response));
            for(var item:items) {
                String key=switch(tool) { case GET_ORDER,LIST_MY_ORDERS -> "orderId"; case GET_VOUCHER,LIST_VOUCHERS -> "voucherId"; default -> "shopId"; };
                if(!(item.get(key) instanceof String value) || !value.matches("[1-9][0-9]{0,18}")) throw invalid();
                if(!list && !id.equals(item.get(key))) throw invalid();
            }
            return new ReadResult(tool,items);
        } catch(SupportException known) { throw known; } catch(RuntimeException malformed) { throw invalid(); }
    }
    @Override public Map<String,Object> cancel(String owner,String operationId,String orderId,String hash) {
        checkOperation(operationId); return object(send(owner,"/operations/"+operationId+"/cancel",json.write(Map.of("orderId",orderId,"parameterHash",hash)),false).orElseThrow(HttpBusinessGateway::invalid));
    }
    @Override public Optional<Map<String,Object>> operation(String owner,String operationId) {
        checkOperation(operationId); return send(owner,"/operations/"+operationId,null,true).map(this::object);
    }
    @Override public void bindPolicy(String shopId,String voucherId,long sequence,String documentId,Integer version,String checksum) {
        if(!voucherId.matches("[1-9][0-9]{0,18}") || !shopId.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Invalid binding scope");
        Map<String,Object> body=new LinkedHashMap<>(); body.put("shopId",shopId); body.put("sequence",sequence); body.put("documentId",documentId); body.put("version",version); body.put("checksum",checksum);
        var response=object(send(null,"/vouchers/"+voucherId+"/policy-binding",json.write(body),false,"PUT").orElseThrow(HttpBusinessGateway::invalid));
        if(!(response.get("bindingVersion") instanceof Number number) || number.longValue()!=sequence) throw invalid();
    }
    @Override public List<Map<String,Object>> shops(String owner) {
        String body=send(owner,"/shops",null,true).orElseThrow(HttpBusinessGateway::invalid); var node=json.tree(body);
        if(!node.isArray() || node.size()>100) throw invalid();
        List<Map<String,Object>> result=new ArrayList<>(); for(var item:node) result.add(object(item.toString())); return result;
    }
    private Optional<String> send(String owner,String path,String body,boolean read) {
        return send(owner,path,body,read,body==null?"GET":"POST");
    }
    private Optional<String> send(String owner,String path,String body,boolean read,String method) {
        if(token.length()<32) throw SupportException.unavailable("BUSINESS_NOT_CONFIGURED","业务服务连接尚未配置");
        if(owner==null ? !(method.equals("PUT") && path.endsWith("/policy-binding")) : !owner.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Invalid authenticated owner");
        for(int attempt=0;attempt<(read?2:1);attempt++) {
            var builder=HttpRequest.newBuilder(base.resolve("/internal/support"+path)).timeout(Duration.ofSeconds(6))
                .header("X-Support-Service-Token",token).header("Content-Type","application/json");
            if(owner!=null) builder.header("X-Support-User-Id",owner);
            var request=builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build();
            try {
                var response=client.send(request,HttpResponse.BodyHandlers.ofString());
                if(response.statusCode()==404 && read) return Optional.empty();
                if(response.statusCode()==401 || response.statusCode()==403) throw SupportException.unavailable("BUSINESS_AUTH_REJECTED","业务服务连接验证失败");
                if(response.statusCode()>=500 || response.statusCode()==429) {
                    if(read && attempt==0) continue;
                    throw SupportException.unavailable(read?"BUSINESS_UNAVAILABLE":"BUSINESS_WRITE_UNKNOWN",read?"业务服务暂时不可用":"操作结果尚未确认，正在查询执行收据");
                }
                if(response.statusCode()!=200 || response.body().length()>200000) throw invalid();
                return Optional.of(response.body());
            } catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw SupportException.unavailable(read?"BUSINESS_INTERRUPTED":"BUSINESS_WRITE_UNKNOWN","业务请求已中断"); }
            catch(IOException unavailable) {
                if(!read || attempt==1) throw SupportException.unavailable(read?"BUSINESS_TIMEOUT":"BUSINESS_WRITE_UNKNOWN",read?"业务查询超时":"操作结果尚未确认，正在查询执行收据");
            }
        }
        throw new IllegalStateException("Unreachable");
    }
    @SuppressWarnings("unchecked") private Map<String,Object> object(String body) {
        try { if(!json.tree(body).isObject()) throw invalid(); return json.read(body,Map.class); }
        catch(SupportException known) { throw known; } catch(RuntimeException malformed) { throw invalid(); }
    }
    private static void checkOperation(String id) { if(id==null || !id.matches("[a-fA-F0-9-]{36}")) throw new IllegalArgumentException("Invalid operation id"); }
    private static SupportException invalid() { return SupportException.unavailable("BUSINESS_PROTOCOL_INVALID","业务服务返回数据未通过校验"); }
}
