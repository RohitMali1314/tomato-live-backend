package com.tomato.live;

import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.math.BigDecimal;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class PaymentService {
    final String secret; final JdbcTemplate db; final ObjectMapper json;final DispatchService dispatch;
    PaymentService(@Value("${tomato.webhook-secret}")String secret,JdbcTemplate db,ObjectMapper json,DispatchService dispatch){this.secret=secret;this.db=db;this.json=json;this.dispatch=dispatch;}
    @Transactional
    public Map<String,Object> process(String signature,byte[] raw){
        if(secret.isBlank())throw new ApiException(503,"PAYMENT_NOT_CONFIGURED","Payment webhook secret not configured");
        try{
            Map<String,String> parts=new HashMap<>();for(String p:signature.split(",")){String[] kv=p.trim().split("=",2);if(kv.length!=2||parts.put(kv[0],kv[1])!=null)throw new Exception();}
            long t=Long.parseLong(parts.get("t")),now=Values.now()/1000;
            if(t<now-300||t>now+300)throw new Exception();
            byte[] prefix=(parts.get("t")+".").getBytes(StandardCharsets.UTF_8);
            byte[] signed=Arrays.copyOf(prefix,prefix.length+raw.length);System.arraycopy(raw,0,signed,prefix.length,raw.length);
            if(!MessageDigest.isEqual(Values.hmac(secret,signed),HexFormat.of().parseHex(parts.get("v1"))))throw new Exception();
        }catch(Exception e){throw new ApiException(401,"INVALID_SIGNATURE","Invalid or stale webhook signature");}
        Map<String,Object> payload;
        try{payload=Values.map(json.readValue(raw,Map.class));}catch(Exception e){throw ApiException.bad("Invalid webhook JSON");}
        String event=Values.str(payload,"id"),type=Values.str(payload,"type");
        if(event.length()>150||!type.equals("payment.succeeded"))throw ApiException.bad("Unsupported payment event");
        var data=Values.map(payload.get("data"));
        String id=Values.str(data,"order_id");BigDecimal amount=Values.money(data.get("amount"));
        var order=dispatch.lockOrder(id);
        if(amount.compareTo((BigDecimal)order.get("total"))!=0)throw ApiException.bad("Payment amount does not match order total");
        if("CANCELLED".equals(order.get("status")))throw ApiException.conflict("Order is cancelled");
        if(Boolean.TRUE.equals(order.get("paid")))throw ApiException.conflict("Order already paid; replay rejected");
        db.update("INSERT INTO payment_events(id,order_id,processed_at) VALUES (?,?,?)",event,id,Values.now());
        db.update("UPDATE orders SET paid=TRUE,updated_at=? WHERE id=?",Values.now(),id);
        return Map.of("received",true,"order_id",id,"paid",true);
    }
}
