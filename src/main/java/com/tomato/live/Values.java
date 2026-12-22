package com.tomato.live;
import java.util.*;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class Values {
    private Values(){}
    static long now(){return System.currentTimeMillis();}
    static String id(){return UUID.randomUUID().toString();}
    static String str(Map<String,Object> m,String... keys){
        for(String key:keys){Object v=m.get(key);if(v instanceof String s && !s.isBlank()) return s;}
        throw ApiException.bad("Required field: "+keys[0]);
    }
    static Object first(Map<String,Object> m,String... keys){for(String k:keys)if(m.get(k)!=null)return m.get(k);return null;}
    static double num(Object v,String name){
        try{double d=Double.parseDouble(String.valueOf(v));if(!Double.isFinite(d))throw new NumberFormatException();return d;}
        catch(Exception e){throw ApiException.bad("Invalid "+name);}
    }
    static int integer(Object v,int min,int max,String name){
        double n=num(v,name);if(n!=Math.rint(n)||n<min||n>max)throw ApiException.bad("Invalid "+name);return (int)n;
    }
    static BigDecimal money(Object v){
        try{BigDecimal b=new BigDecimal(String.valueOf(v)).setScale(2,RoundingMode.UNNECESSARY);if(b.signum()<=0||b.compareTo(new BigDecimal("9999999999.99"))>0)throw new Exception();return b;}
        catch(Exception e){throw ApiException.bad("Amount must be positive with at most two decimal places");}
    }
    @SuppressWarnings("unchecked") static Map<String,Object> map(Object x){if(x instanceof Map<?,?> m)return (Map<String,Object>)m;throw ApiException.bad("Expected JSON object");}
    record Point(double lat,double lng){
        Point {if(!Double.isFinite(lat)||!Double.isFinite(lng)||Math.abs(lat)>90||Math.abs(lng)>180)throw ApiException.bad("Coordinates out of range");}
    }
    static Point point(Map<String,Object> m){return new Point(num(first(m,"lat","latitude"),"latitude"),num(first(m,"lng","lon","longitude"),"longitude"));}
    static double distance(Point a,Point b){
        double dy=Math.toRadians(b.lat-a.lat),dx=Math.toRadians(b.lng-a.lng);
        double h=Math.pow(Math.sin(dy/2),2)+Math.cos(Math.toRadians(a.lat))*Math.cos(Math.toRadians(b.lat))*Math.pow(Math.sin(dx/2),2);
        return 6371*2*Math.asin(Math.sqrt(Math.max(0,Math.min(1,h))));
    }
    static byte[] hmac(String secret,byte[] data){
        try{Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));return mac.doFinal(data);}catch(Exception e){throw new IllegalStateException(e);}
    }
    static String sha(byte[] data){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));}catch(Exception e){throw new IllegalStateException(e);}}
}
