package com.tomato.live;

import java.util.*;
import java.util.concurrent.*;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;

@Service
class DispatchService {
    final JdbcTemplate db;
    final TransactionTemplate tx;
    final double radius;
    final int timeout;
    final ExecutorService workers;
    final int parallelism;
    DispatchService(JdbcTemplate db,PlatformTransactionManager manager,
                    @Value("${tomato.radius-km}") double radius,@Value("${tomato.offer-seconds}") int timeout,@Value("${tomato.dispatch-parallelism:6}") int parallelism){
        this.db=db;this.tx=new TransactionTemplate(manager);this.radius=radius;this.timeout=timeout;
        if(radius<=0||radius>100||timeout<1||parallelism<1||parallelism>12)throw new IllegalArgumentException("Invalid dispatch settings");
        this.parallelism=parallelism;
        this.workers=Executors.newFixedThreadPool(parallelism);
    }
    @PreDestroy void shutdown(){workers.shutdownNow();
    }
    Map<String,Object> lockOrder(String id){
        var rows=db.queryForList("SELECT * FROM orders WHERE id=? FOR UPDATE",id);
        if(rows.isEmpty())throw ApiException.missing("Order not found");return rows.getFirst();
    }
    static String s(Map<String,Object> m,String key){return (String)m.get(key);}
    static long l(Map<String,Object> m,String key){return ((Number)m.get(key)).longValue();}
    static double d(Map<String,Object> m,String key){return ((Number)m.get(key)).doubleValue();}
    void enqueue(String orderId,long due){db.update("INSERT INTO dispatch_jobs(order_id,due_at) VALUES (?,?)",orderId,due);}
    void release(String rider){if(rider!=null&&db.update("UPDATE actors SET load_count=load_count-1 WHERE id=? AND load_count>0",rider)!=1)throw new IllegalStateException("Capacity invariant violated");}
    void closeOffers(String orderId,String status){
        for(var o:db.queryForList("SELECT * FROM offers WHERE order_id=? AND status='PENDING'",orderId)){
            db.update("UPDATE offers SET status=? WHERE id=?",status,o.get("id"));release(s(o,"rider_id"));
        }
    }
    @Scheduled(fixedDelay=250)
    void work(){
        try{
            var ids=db.queryForList("SELECT order_id FROM dispatch_jobs WHERE due_at<=? ORDER BY due_at LIMIT ?",String.class,Values.now(),parallelism*4);
            // Each job locks its order and conditionally reserves capacity in its own transaction.
            // Bounded parallelism overlaps cloud DB round trips without flooding the pool.
            List<Callable<Void>> jobs=new ArrayList<>();
            for(String id:ids)jobs.add(()->{try{tx.executeWithoutResult(t->dispatch(id));}catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("Dispatch retry for {}",id,e);}return null;});
            workers.invokeAll(jobs);
        }catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("Dispatch polling failed",e);}
    }
    void dispatch(String id){
        var order=lockOrder(id);long now=Values.now();
        var jobs=db.queryForList("SELECT due_at FROM dispatch_jobs WHERE order_id=?",id);
        if(jobs.isEmpty()||l(jobs.getFirst(),"due_at")>now)return;
        if(!"READY".equals(s(order,"status"))||order.get("rider_id")!=null){db.update("DELETE FROM dispatch_jobs WHERE order_id=?",id);return;}
        var pending=db.queryForList("SELECT * FROM offers WHERE order_id=? AND status='PENDING'",id);
        if(!pending.isEmpty()){
            var offer=pending.getFirst();long expiry=l(offer,"expires_at");
            if(expiry>now){db.update("UPDATE dispatch_jobs SET due_at=? WHERE order_id=?",expiry,id);return;}
            closeOffers(id,"EXPIRED");
            // End the expiry transaction before acquiring a different rider's capacity lock.
            db.update("UPDATE dispatch_jobs SET due_at=? WHERE order_id=?",now,id);
            return;
        }
        var pickup=new Values.Point(d(order,"pickup_lat"),d(order,"pickup_lng"));
        double latSpan=radius/110.5;
        double lngSpan=Math.min(180,radius/(110.5*Math.max(0.001,Math.abs(Math.cos(Math.toRadians(pickup.lat()))))));
        // One city, use indexed bounding box then exact Haversine sorting.
        var candidates=db.queryForList("""
            SELECT a.id,l.lat,l.lng FROM rider_locations l JOIN actors a ON a.id=l.rider_id
            WHERE l.seen_at>? AND a.load_count<a.capacity
              AND l.lat BETWEEN ? AND ? AND (ABS(l.lng-?)<=? OR ABS(l.lng-?)>=?)
              AND NOT EXISTS (SELECT 1 FROM offers o WHERE o.order_id=? AND o.rider_id=a.id AND o.status='EXPIRED' AND o.created_at>?)
            """,now-60000,pickup.lat()-latSpan,pickup.lat()+latSpan,pickup.lng(),lngSpan,pickup.lng(),360-lngSpan,id,now-120000);
        candidates.removeIf(c->Values.distance(pickup,new Values.Point(d(c,"lat"),d(c,"lng")))>radius);
        candidates.sort(Comparator.comparingDouble(c->Values.distance(pickup,new Values.Point(d(c,"lat"),d(c,"lng")))));
        for(var r:candidates){
            String rider=s(r,"id");
            // Conditional UPDATE obtains rider row lock and rechecks capacity after waiting.
            int reserved=db.update("""
                UPDATE actors SET load_count=load_count+1 WHERE id=? AND role='RIDER' AND load_count<capacity
                AND EXISTS (SELECT 1 FROM rider_locations WHERE rider_id=? AND seen_at>?)
                """,rider,rider,Values.now()-60000);
            if(reserved!=1)continue;
            long offered=Values.now(),expiry=offered+timeout*1000L;
            db.update("INSERT INTO offers(id,order_id,rider_id,status,expires_at,created_at) VALUES (?,?,?,'PENDING',?,?)",Values.id(),id,rider,expiry,offered);
            db.update("UPDATE dispatch_jobs SET due_at=? WHERE order_id=?",expiry,id);
            return;
        }
        db.update("UPDATE dispatch_jobs SET due_at=? WHERE order_id=?",now+1000,id);
    }
    @Transactional
    public Map<String,Object> accept(String rider,String offerId){
        var initial=db.queryForList("SELECT order_id,rider_id FROM offers WHERE id=?",offerId);
        if(initial.isEmpty())throw ApiException.missing("Offer not found");
        var ref=initial.getFirst();
        if(!rider.equals(s(ref,"rider_id")))throw ApiException.forbidden();
        String id=s(ref,"order_id");var order=lockOrder(id);
        var offer=db.queryForMap("SELECT * FROM offers WHERE id=?",offerId);
        if("ACCEPTED".equals(s(offer,"status"))&&rider.equals(s(order,"rider_id")))return Map.of("offer_id",offerId,"order_id",id,"status","ACCEPTED");
        long now=Values.now();
        if(!"PENDING".equals(s(offer,"status"))||l(offer,"expires_at")<=now||!"READY".equals(s(order,"status"))||order.get("rider_id")!=null)throw ApiException.conflict("Offer expired or order no longer available");
        Long seen=db.queryForObject("SELECT seen_at FROM rider_locations WHERE rider_id=?",Long.class,rider);
        if(seen==null||seen<=now-60000)throw ApiException.conflict("Rider is offline");
        // Reservation already charged when offer was created. Accept preserves it.
        db.update("UPDATE orders SET rider_id=?,assigned_at=?,updated_at=? WHERE id=?",rider,now,now,id);
        db.update("UPDATE offers SET status='ACCEPTED' WHERE id=?",offerId);
        db.update("DELETE FROM dispatch_jobs WHERE order_id=?",id);
        return Map.of("offer_id",offerId,"order_id",id,"status","ACCEPTED");
    }
    List<Map<String,Object>> offers(String rider){
        return db.queryForList("SELECT id AS offer_id,order_id FROM offers WHERE rider_id=? AND status='PENDING' AND expires_at>? ORDER BY created_at",rider,Values.now());
    }
}
