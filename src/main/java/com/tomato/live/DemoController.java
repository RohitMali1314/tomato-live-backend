package com.tomato.live;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;

/** Evaluation-only mock provider. The browser never receives the webhook secret. */
@RestController
class DemoController {
    final boolean enabled; final String secret;
    final Auth auth; final OrderService orders; final PaymentService payments; final ObjectMapper json;
    DemoController(@Value("${tomato.eval-enabled}")boolean enabled,
                   @Value("${tomato.webhook-secret}")String secret,
                   Auth auth,OrderService orders,PaymentService payments,ObjectMapper json){
        this.enabled=enabled;this.secret=secret;this.auth=auth;this.orders=orders;this.payments=payments;this.json=json;
    }
    @GetMapping("/api/demo/config") Map<String,Object> config(){return Map.of("enabled",enabled);}
    @Operation(summary="Evaluation demo only: generate a signed mock payment on the server")
    @SecurityRequirement(name="bearerAuth")
    @PostMapping("/api/eval/orders/{id}/mock-payment")
    Map<String,Object> mockPayment(HttpServletRequest request,@PathVariable String id){
        if(!enabled)throw ApiException.missing("Endpoint not found");
        if(secret.isBlank())throw new ApiException(503,"PAYMENT_NOT_CONFIGURED","Payment webhook secret not configured");
        var actor=auth.require(request,"CUSTOMER");var order=orders.get(actor,id);
        if(Boolean.TRUE.equals(order.get("paid")))return Map.of("received",true,"paid",true,"order_id",id,"already_paid",true);
        byte[] body;
        try{
            body=json.writeValueAsBytes(Map.of("id","demo-"+Values.id(),"type","payment.succeeded",
                    "data",Map.of("order_id",id,"amount",order.get("total"))));
        }catch(Exception e){throw new IllegalStateException(e);}
        long t=Values.now()/1000;
        byte[] prefix=(t+".").getBytes(StandardCharsets.UTF_8);
        byte[] signed=java.util.Arrays.copyOf(prefix,prefix.length+body.length);
        System.arraycopy(body,0,signed,prefix.length,body.length);
        String signature="t="+t+",v1="+HexFormat.of().formatHex(Values.hmac(secret,signed));
        // Invoke the same transactional verifier used by the real webhook endpoint.
        return payments.process(signature,body);
    }
}
