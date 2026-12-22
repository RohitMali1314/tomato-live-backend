package com.tomato.live;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import com.fasterxml.jackson.databind.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Optional OpenAI-compatible function-call planner. No model-written facts reach the customer. */
@Component
class ToolRouter {
    final String url,key,model;final ObjectMapper json;
    final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    ToolRouter(@Value("${tomato.ai-url}")String url,@Value("${tomato.ai-key}")String key,@Value("${tomato.ai-model}")String model,ObjectMapper json){this.url=url;this.key=key;this.model=model;this.json=json;}
    boolean configured(){return !url.isBlank()&&!key.isBlank();}
    boolean plan(String question,String authorizedId){
        if(!configured())return false;
        try{
            Map<String,Object> function=Map.of("name","get_order_tracking","description","Fetch current status, ETA and operational delay reason of the authorized order","parameters",Map.of("type","object","properties",Map.of("order_id",Map.of("type","string")),"required",List.of("order_id"),"additionalProperties",false));
            Map<String,Object> payload=Map.of("model",model,"messages",List.of(Map.of("role","system","content","Call get_order_tracking for this exact authorized ID: "+authorizedId+". Do not answer directly."),Map.of("role","user","content",question)),"tools",List.of(Map.of("type","function","function",function)),"tool_choice",Map.of("type","function","function",Map.of("name","get_order_tracking")));
            var request=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(6)).header("Authorization","Bearer "+key).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
            var resp=client.send(request,HttpResponse.BodyHandlers.ofString());
            if(resp.statusCode()!=200)return false;
            var calls=json.readTree(resp.body()).path("choices").path(0).path("message").path("tool_calls");
            for(JsonNode call:calls){
                var f=call.path("function");
                if(f.path("name").asText().equals("get_order_tracking")&&json.readTree(f.path("arguments").asText()).path("order_id").asText().equals(authorizedId))return true;
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();}catch(Exception ignored){/* Use the local tool router. */}
        return false;
    }
}
