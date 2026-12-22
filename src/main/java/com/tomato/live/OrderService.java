package com.tomato.live;

import java.math.BigDecimal;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Service
class OrderService {
    final JdbcTemplate db;
    final DispatchService dispatch;
    final TransactionTemplate tx;
    final ObjectMapper json;
    record Origin(Values.Point point,long expiresAt){}
    final java.util.concurrent.ConcurrentHashMap<String,Origin> restaurantOrigins=new java.util.concurrent.ConcurrentHashMap<>();
    Values.Point restaurantOrigin(String id){
        long now=Values.now();
        Origin known=restaurantOrigins.get(id);
        if(known!=null&&known.expiresAt()>now)return known.point();
        var restaurants=db.queryForList("SELECT lat,lng FROM actors WHERE id=? AND role='RESTAURANT'",id);
        if(restaurants.isEmpty())throw ApiException.bad("Unknown restaurant");
        var r=restaurants.getFirst();
        var point=new Values.Point(DispatchService.d(r,"lat"),DispatchService.d(r,"lng"));
        if(restaurantOrigins.size()>=2048)restaurantOrigins.entrySet().removeIf(e->e.getValue().expiresAt()<=now);
        if(restaurantOrigins.size()<2048)restaurantOrigins.put(id,new Origin(point,now+30000));
        return point;
    }
    OrderService(JdbcTemplate db,DispatchService dispatch,PlatformTransactionManager manager,ObjectMapper json){
        this.db=db;this.dispatch=dispatch;this.tx=new TransactionTemplate(manager);this.json=json;
    }
    void health(){db.queryForObject("SELECT 1",Integer.class);}
    List<Map<String,Object>> activeOrders(){return db.queryForList("SELECT * FROM orders WHERE status NOT IN ('DELIVERED','CANCELLED') ORDER BY updated_at LIMIT 200");}
    Map<String,Object> raw(String id){var rows=db.queryForList("SELECT * FROM orders WHERE id=?",id);if(rows.isEmpty())throw ApiException.missing("Order not found");return rows.getFirst();}
    void authorize(Auth.Actor a,Map<String,Object> o){
        boolean allowed=switch(a.role()){
            case "ADMIN" -> true;
            case "CUSTOMER" -> a.id().equals(o.get("customer_id"));
            case "RESTAURANT" -> a.id().equals(o.get("restaurant_id"));
            case "RIDER" -> a.id().equals(o.get("rider_id"));
            default -> false;
        };if(!allowed)throw ApiException.forbidden();
    }
    Map<String,Object> view(Map<String,Object> o){
        Map<String,Object> result=new LinkedHashMap<>(o);result.remove("request_hash");result.remove("idem_key");return result;
    }
    Map<String,Object> get(Auth.Actor actor,String id){var o=raw(id);authorize(actor,o);return view(o);}
    Map<String,Object> create(Auth.Actor actor,String key,Map<String,Object> in){
        if(key==null||key.isBlank()||key.length()>200)throw ApiException.bad("Idempotency-Key must contain 1-200 characters");
        String restaurant=Values.str(in,"restaurant_id","restaurantId");
        var pickup=restaurantOrigin(restaurant);
        Object p=Values.first(in,"pickup","pickup_location","restaurant_location");
        if(p instanceof Map<?,?>)pickup=Values.point(Values.map(p));
        Object destination=Values.first(in,"dropoff","delivery_location","delivery_address","destination","dropoff_location","customer_location","delivery","drop_off");
        Values.Point drop;
        if(destination instanceof Map<?,?> coords)drop=Values.point(Values.map(coords));
        else if(Values.first(in,"dropoff_lat","delivery_lat","delivery_latitude","lat")!=null)drop=new Values.Point(Values.num(Values.first(in,"dropoff_lat","delivery_lat","delivery_latitude","lat"),"lat"),Values.num(Values.first(in,"dropoff_lng","delivery_lng","delivery_longitude","lng"),"lng"));
        else {
            var c=db.queryForMap("SELECT lat,lng FROM actors WHERE id=?",actor.id());
            drop=new Values.Point(DispatchService.d(c,"lat"),DispatchService.d(c,"lng"));
        }
        BigDecimal total;
        Object amount=Values.first(in,"total","amount","total_amount");
        if(amount!=null)total=Values.money(amount);
        else {
            if(!(in.get("items") instanceof List<?> items)||items.isEmpty()||items.size()>100)throw ApiException.bad("Provide total or 1-100 priced items");
            BigDecimal sum=BigDecimal.ZERO;
            for(Object item:items){var m=Values.map(item);sum=sum.add(Values.money(Values.first(m,"price","unit_price")).multiply(BigDecimal.valueOf(Values.integer(Values.first(m,"quantity","qty"),1,100,"quantity"))));}
            total=Values.money(sum);
        }
        String fingerprint;
        try{fingerprint=Values.sha(json.writer().with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsBytes(in));}catch(Exception e){throw ApiException.bad("Invalid request");}
        String id=Values.id();long now=Values.now();
        var finalPickup=pickup;var finalDrop=drop;var finalTotal=total;
        try{
            tx.executeWithoutResult(t->db.update("""
                INSERT INTO orders(id,customer_id,restaurant_id,status,total,pickup_lat,pickup_lng,drop_lat,drop_lng,created_at,updated_at,idem_key,request_hash)
                VALUES (?,?,?,'PLACED',?,?,?,?,?,?,?,?,?)
                """,id,actor.id(),restaurant,finalTotal,finalPickup.lat(),finalPickup.lng(),finalDrop.lat(),finalDrop.lng(),now,now,key,fingerprint));
            Map<String,Object> response=new LinkedHashMap<>();
            response.put("id",id);response.put("customer_id",actor.id());response.put("restaurant_id",restaurant);
            response.put("rider_id",null);response.put("status","PLACED");response.put("total",finalTotal);response.put("paid",false);
            response.put("pickup_lat",finalPickup.lat());response.put("pickup_lng",finalPickup.lng());
            response.put("drop_lat",finalDrop.lat());response.put("drop_lng",finalDrop.lng());
            response.put("created_at",now);response.put("updated_at",now);response.put("assigned_at",null);
            return response;
        }catch(DuplicateKeyException e){
            var rows=db.queryForList("SELECT * FROM orders WHERE customer_id=? AND idem_key=?",actor.id(),key);
            if(rows.isEmpty())throw e;
            if(!fingerprint.equals(rows.getFirst().get("request_hash")))throw ApiException.conflict("Idempotency-Key reused with different request");
            return view(rows.getFirst());
        }
    }
    @Transactional
    public Map<String,Object> transition(Auth.Actor actor,String id,String next){
        var o=dispatch.lockOrder(id);authorize(actor,o);
        String current=DispatchService.s(o,"status");
        next=next.toUpperCase(Locale.ROOT);String role=actor.role();
        boolean admin=role.equals("ADMIN");
        boolean allowed=switch(next){
            case "ACCEPTED" -> current.equals("PLACED")&&(admin||role.equals("RESTAURANT"))&&Boolean.TRUE.equals(o.get("paid"));
            case "READY" -> current.equals("ACCEPTED")&&(admin||role.equals("RESTAURANT"));
            case "PICKED_UP" -> current.equals("READY")&&o.get("rider_id")!=null&&(admin||role.equals("RIDER"));
            case "DELIVERED" -> current.equals("PICKED_UP")&&(admin||role.equals("RIDER"));
            case "CANCELLED" -> (current.equals("PLACED")||current.equals("ACCEPTED")||current.equals("READY"))&&(admin||role.equals("CUSTOMER")||role.equals("RESTAURANT"));
            default -> false;
        };
        if(!allowed)throw ApiException.conflict("Illegal transition from "+current+" to "+next+" (check actor, payment and assignment)");
        long now=Values.now();
        if(next.equals("READY"))dispatch.enqueue(id,now);
        if(next.equals("CANCELLED")){
            dispatch.closeOffers(id,"CANCELLED");
            db.update("DELETE FROM dispatch_jobs WHERE order_id=?",id);
            dispatch.release(DispatchService.s(o,"rider_id"));
        }
        if(next.equals("DELIVERED"))dispatch.release(DispatchService.s(o,"rider_id"));
        db.update("UPDATE orders SET status=?,updated_at=? WHERE id=?",next,now,id);
        o.put("status",next);o.put("updated_at",now);
        return view(o);
    }
}
