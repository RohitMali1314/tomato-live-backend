package com.tomato.live;

import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;
import jakarta.servlet.http.HttpServletRequest;

@Component
class Auth {
    record Actor(String id,String role){}
    private final String secret;
    private final ObjectMapper json;
    private final JdbcTemplate db;
    Auth(@Value("${tomato.jwt-secret}") String key,ObjectMapper json,JdbcTemplate db){
        if(!key.isBlank()&&key.length()<32)throw new IllegalStateException("JWT_SECRET must be at least 32 characters");
        this.secret=key.isBlank()?UUID.randomUUID()+UUID.randomUUID().toString():key;
        this.json=json;this.db=db;
    }
    private static String enc(byte[] b){return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
    String issue(String id,String role){
        try{
            String header=enc("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            String payload=enc(json.writeValueAsBytes(Map.of("sub",id,"role",role,"iat",System.currentTimeMillis()/1000,"exp",System.currentTimeMillis()/1000+86400)));
            String input=header+"."+payload;
            return input+"."+enc(Values.hmac(secret,input.getBytes(StandardCharsets.UTF_8)));
        }catch(Exception e){throw new IllegalStateException(e);}
    }
    Actor require(HttpServletRequest req,String... allowed){
        String h=req.getHeader("Authorization");
        if(h==null||!h.startsWith("Bearer "))throw unauthorized();
        Actor a;
        try{
            if(h.length()>8192)throw unauthorized();
            String[] p=h.substring(7).split("\\.",-1);
            if(p.length!=3||!MessageDigest.isEqual(Values.hmac(secret,(p[0]+"."+p[1]).getBytes(StandardCharsets.UTF_8)),Base64.getUrlDecoder().decode(p[2])))throw unauthorized();
            var node=json.readTree(Base64.getUrlDecoder().decode(p[1]));
            if(node.path("exp").asLong()<=System.currentTimeMillis()/1000)throw unauthorized();
            String id=node.path("sub").asText(),role=node.path("role").asText();
            Integer count=db.queryForObject("SELECT COUNT(*) FROM actors WHERE id=? AND role=?",Integer.class,id,role);
            if(count==null||count!=1)throw unauthorized();
            a=new Actor(id,role);
        }catch(Exception e){throw unauthorized();}
        if(allowed.length>0&&!Arrays.asList(allowed).contains(a.role()))throw ApiException.forbidden();
        return a;
    }
    private ApiException unauthorized(){return new ApiException(401,"UNAUTHORIZED","Valid bearer JWT required");}
    void rider(Auth.Actor actor,String id){if(!actor.role.equals("ADMIN")&&(!actor.role.equals("RIDER")||!actor.id.equals(id)))throw ApiException.forbidden();}
}
