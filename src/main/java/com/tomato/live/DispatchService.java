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
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.scheduling.annotation.Scheduled;

@Service
class DispatchService {
    final JdbcTemplate db;
    final TransactionTemplate tx;
    final double radius;
    final int timeout;
    final ExecutorService workers;
    final int parallelism;
    final boolean postgres;
    final boolean batching;
    final SurgeService surge;
    record OfferSnapshot(List<Map<String,Object>> rows,long validUntil){}
    final ConcurrentHashMap<String,OfferSnapshot> offerCache=new ConcurrentHashMap<>();

    // PostgreSQL-only fast path. The outer transaction already holds the order lock.
    // SKIP LOCKED avoids waiting on a rider being reserved by another worker.
    static final String PG_ASSIGN_SQL="""
        WITH candidate AS MATERIALIZED (
            SELECT a.id FROM rider_locations l JOIN actors a ON a.id=l.rider_id
            CROSS JOIN LATERAL (
                SELECT 12742.0*asin(sqrt(LEAST(1.0,GREATEST(0.0,
                    power(sin(radians(l.lat-?)/2),2)
                    +cos(radians(?))*cos(radians(l.lat))*power(sin(radians(l.lng-?)/2),2)
                )))) AS km
            ) dist
            WHERE l.seen_at>? AND a.role='RIDER' AND a.load_count<a.capacity
              AND l.lat BETWEEN ? AND ? AND (ABS(l.lng-?)<=? OR ABS(l.lng-?)>=?)
              AND dist.km<=?
              AND NOT EXISTS (SELECT 1 FROM offers o WHERE o.order_id=? AND o.rider_id=a.id AND o.status='EXPIRED' AND o.created_at>?)
            ORDER BY dist.km,a.id LIMIT 1 FOR UPDATE OF a SKIP LOCKED
        ), reserved AS (
            UPDATE actors a SET load_count=a.load_count+1 FROM candidate c
            WHERE a.id=c.id AND a.load_count<a.capacity
            RETURNING a.id
        ), inserted AS (
            INSERT INTO offers(id,order_id,rider_id,status,expires_at,created_at)
            SELECT ?,?,id,'PENDING',?,? FROM reserved RETURNING rider_id
        ), reschedule AS (
            UPDATE dispatch_jobs SET due_at=CASE WHEN EXISTS(SELECT 1 FROM inserted) THEN ? ELSE ? END
            WHERE order_id=? RETURNING order_id
        )
        SELECT rider_id FROM inserted
        """;
    // Optional bonus modifies only candidate ranking, not row locks, radius or reservation.
    // Two indexed lookups cover an existing assigned READY order or a live pending offer.
    static final String PG_BATCH_SQL=PG_ASSIGN_SQL.replace("WHERE l.seen_at>?", """
        CROSS JOIN (SELECT CAST(? AS DOUBLE PRECISION) AS pickup_lat,
            CAST(? AS DOUBLE PRECISION) AS pickup_lng,CAST(? AS DOUBLE PRECISION) AS drop_lat,
            CAST(? AS DOUBLE PRECISION) AS drop_lng,CAST(? AS BIGINT) AS now_ms,
            CAST(? AS DOUBLE PRECISION) AS bonus) route_target
        WHERE l.seen_at>?
        """).replace("ORDER BY dist.km,a.id", """
        ORDER BY dist.km-CASE WHEN a.load_count=1 AND a.capacity>=2 AND (
            EXISTS (SELECT 1 FROM orders b WHERE b.rider_id=a.id AND b.status='READY' AND %s)
            OR EXISTS (SELECT 1 FROM offers bo JOIN orders b ON b.id=bo.order_id
                WHERE bo.rider_id=a.id AND bo.status='PENDING' AND bo.expires_at>route_target.now_ms
                  AND b.status='READY' AND b.rider_id IS NULL AND %s)
        ) THEN route_target.bonus ELSE 0 END,dist.km,a.id
        """.formatted(RoutePlanner.compatibleSql("b","route_target"),RoutePlanner.compatibleSql("b","route_target")));
    void invalidateOffers(String rider){
        // Publish only after commit. A concurrent GET that read the old snapshot
        // can be stale for at most the short TTL; accepting always reads the DB.
        Runnable invalidate=()->offerCache.remove(rider);
        if(TransactionSynchronizationManager.isSynchronizationActive()){
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
                @Override public void afterCommit(){invalidate.run();}
            });
        }else invalidate.run();
    }
    DispatchService(JdbcTemplate db,PlatformTransactionManager manager,
                    @Value("${tomato.radius-km}") double radius,@Value("${tomato.offer-seconds}") int timeout,@Value("${tomato.dispatch-parallelism:6}") int parallelism,@Value("${spring.datasource.url}") String jdbcUrl,
                    @Value("${tomato.batching-enabled:true}") boolean batching,SurgeService surge){
        this.db=db;this.tx=new TransactionTemplate(manager);this.radius=radius;this.timeout=timeout;
        if(radius<=0||radius>100||timeout<1||parallelism<1||parallelism>12)throw new IllegalArgumentException("Invalid dispatch settings");
        this.parallelism=parallelism;this.postgres=jdbcUrl.startsWith("jdbc:postgresql:");this.batching=batching;this.surge=surge;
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
            db.update("UPDATE offers SET status=? WHERE id=?",status,o.get("id"));release(s(o,"rider_id"));invalidateOffers(s(o,"rider_id"));
        }
    }
    @Scheduled(fixedDelay=250)
    void work(){
        try{
            long now=Values.now();
            var candidates=db.queryForList("""
                SELECT j.order_id,j.due_at,o.pickup_lat,o.pickup_lng FROM dispatch_jobs j
                JOIN orders o ON o.id=j.order_id WHERE j.due_at<=?
                  AND (EXISTS (SELECT 1 FROM offers o WHERE o.order_id=j.order_id AND o.status='PENDING')
                    OR EXISTS (SELECT 1 FROM rider_locations l JOIN actors a ON a.id=l.rider_id
                        WHERE l.seen_at>? AND a.load_count<a.capacity))
                ORDER BY j.due_at LIMIT ?
                """,now,now-60000,parallelism*(surge.enabled?8:4));
            // Bounded boost on an oldest-first candidate window. Even a surge job cannot
            // jump more than 3 seconds of due-time priority; no permanent starvation.
            if(surge.enabled){
                Map<String,Long> rank=new HashMap<>();
                for(var c:candidates)rank.put(s(c,"order_id"),l(c,"due_at")-surge.pressure(d(c,"pickup_lat"),d(c,"pickup_lng")).boostMs());
                candidates.sort(Comparator.comparingLong(c->rank.get(s(c,"order_id"))));
            }
            var ids=candidates.stream().limit(parallelism*4L).map(c->s(c,"order_id")).toList();
            // Each job locks its order and conditionally reserves capacity in its own transaction.
            // Bounded parallelism overlaps cloud DB round trips without flooding the pool.
            List<Callable<Void>> jobs=new ArrayList<>();
            for(String id:ids)jobs.add(()->{try{tx.executeWithoutResult(t->dispatch(id));}catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("Dispatch retry for {}",id,e);}return null;});
            workers.invokeAll(jobs);
        }catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("Dispatch polling failed",e);}
    }
    void dispatch(String id){
        Map<String,Object> order; long due;
        if(postgres){
            var locked=db.queryForList("SELECT o.*,j.due_at FROM orders o JOIN dispatch_jobs j ON j.order_id=o.id WHERE o.id=? FOR UPDATE OF o",id);
            if(locked.isEmpty())return;
            order=locked.getFirst();due=l(order,"due_at");
        }else{
            order=lockOrder(id);
            var jobs=db.queryForList("SELECT due_at FROM dispatch_jobs WHERE order_id=?",id);
            if(jobs.isEmpty())return;
            due=l(jobs.getFirst(),"due_at");
        }
        long now=Values.now();
        if(due>now)return;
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
        if(postgres){
            long offered=Values.now(),expiry=offered+timeout*1000L;
            List<Object> args=new ArrayList<>(List.of(pickup.lat(),pickup.lat(),pickup.lng()));
            if(batching)args.addAll(List.of(pickup.lat(),pickup.lng(),d(order,"drop_lat"),d(order,"drop_lng"),
                offered,surge.pressure(pickup.lat(),pickup.lng()).batchBonus()));
            args.addAll(List.of(offered-60000,pickup.lat()-latSpan,pickup.lat()+latSpan,pickup.lng(),lngSpan,
                pickup.lng(),360-lngSpan,radius,id,offered-120000,Values.id(),id,expiry,offered,expiry,offered+1500,id));
            var selected=db.queryForList(batching?PG_BATCH_SQL:PG_ASSIGN_SQL,String.class,args.toArray());
            if(!selected.isEmpty())invalidateOffers(selected.getFirst());
            return;
        }
        // H2 compatibility path: indexed bounding box then exact Haversine sorting.
        var candidates=db.queryForList("""
            SELECT a.id,a.load_count,a.capacity,l.lat,l.lng FROM rider_locations l JOIN actors a ON a.id=l.rider_id
            WHERE l.seen_at>? AND a.load_count<a.capacity
              AND l.lat BETWEEN ? AND ? AND (ABS(l.lng-?)<=? OR ABS(l.lng-?)>=?)
              AND NOT EXISTS (SELECT 1 FROM offers o WHERE o.order_id=? AND o.rider_id=a.id AND o.status='EXPIRED' AND o.created_at>?)
            """,now-60000,pickup.lat()-latSpan,pickup.lat()+latSpan,pickup.lng(),lngSpan,pickup.lng(),360-lngSpan,id,now-120000);
        candidates.removeIf(c->Values.distance(pickup,new Values.Point(d(c,"lat"),d(c,"lng")))>radius);
        Set<String> compatible=new HashSet<>();
        if(batching && candidates.stream().anyMatch(c->l(c,"load_count")==1&&l(c,"capacity")>=2)){
            var occupied=db.queryForList("""
                SELECT b.rider_id,b.pickup_lat,b.pickup_lng,b.drop_lat,b.drop_lng FROM orders b
                    JOIN actors a ON a.id=b.rider_id WHERE b.status='READY' AND a.load_count=1 AND a.capacity>=2
                UNION ALL
                SELECT bo.rider_id,b.pickup_lat,b.pickup_lng,b.drop_lat,b.drop_lng FROM offers bo
                    JOIN orders b ON b.id=bo.order_id JOIN actors a ON a.id=bo.rider_id
                    WHERE bo.status='PENDING' AND bo.expires_at>? AND b.status='READY' AND b.rider_id IS NULL
                        AND a.load_count=1 AND a.capacity>=2
                """,now);
            for(var b:occupied)if(RoutePlanner.compatible(order,b))compatible.add(s(b,"rider_id"));
        }
        double bonus=surge.pressure(pickup.lat(),pickup.lng()).batchBonus();
        candidates.sort(Comparator.<Map<String,Object>>comparingDouble(c->Values.distance(pickup,new Values.Point(d(c,"lat"),d(c,"lng")))
            -(batching&&l(c,"load_count")==1&&compatible.contains(s(c,"id"))?bonus:0))
            .thenComparingDouble(c->Values.distance(pickup,new Values.Point(d(c,"lat"),d(c,"lng")))).thenComparing(c->s(c,"id")));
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
            invalidateOffers(rider);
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
        invalidateOffers(rider);
        return Map.of("offer_id",offerId,"order_id",id,"status","ACCEPTED");
    }
    List<Map<String,Object>> offers(String rider){
        long now=Values.now();
        if(offerCache.size()>4096)offerCache.entrySet().removeIf(e->e.getValue().validUntil()<=now);
        OfferSnapshot snapshot=offerCache.get(rider);
        if(snapshot==null||snapshot.validUntil()<=now){
            // Never hold a cache map lock across a JDBC query / transaction commit.
            snapshot=readOffers(rider,now);
            if(offerCache.size()<4096||offerCache.containsKey(rider))offerCache.put(rider,snapshot);
        }
        List<Map<String,Object>> response=new ArrayList<>();
        for(var offer:snapshot.rows())if(l(offer,"expires_at")>now){
            response.add(Map.of("offer_id",offer.get("offer_id"),"order_id",offer.get("order_id")));
        }
        return response;
    }
    OfferSnapshot readOffers(String rider,long now){
        var pending=db.queryForList("SELECT id AS offer_id,order_id,expires_at FROM offers WHERE rider_id=? AND status='PENDING' AND expires_at>? ORDER BY created_at",rider,now);
        return new OfferSnapshot(List.copyOf(pending),now+5000);
    }
}
