package com.tomato.live;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Small, periodically refreshed grid snapshot; no database round-trip per order decision. */
@Service
class SurgeService {
    static final double CELL_DEGREES=0.025;
    static final long STALE_MS=15000;
    record Zone(int latCell,int lngCell){}
    record Pressure(long demand,long availableSlots,long sampledAt){
        double ratio(){return (double)demand/Math.max(1,availableSlots);}
        String tier(){return demand>=3&&ratio()>=2?"SURGE":demand>=3&&ratio()>=1?"BUSY":"NORMAL";}
        long boostMs(){return switch(tier()){case "SURGE"->3000;case "BUSY"->1500;default->0;};}
        double batchBonus(){return switch(tier()){case "SURGE"->0.75;case "BUSY"->0.55;default->0.35;};}
    }
    record Snapshot(Map<Zone,Pressure> zones,long sampledAt){}
    private static final Pressure NORMAL=new Pressure(0,0,0);
    final boolean enabled;final JdbcTemplate db;
    private volatile Snapshot snapshot=new Snapshot(Map.of(),0);

    SurgeService(JdbcTemplate db,@Value("${tomato.surge-enabled:true}")boolean enabled){
        this.db=db;this.enabled=enabled;
    }
    static Zone zone(double lat,double lng){
        return new Zone((int)Math.floor(lat/CELL_DEGREES),(int)Math.floor(lng/CELL_DEGREES));
    }
    @Scheduled(fixedDelay=4000)
    void refresh(){
        if(!enabled)return;
        long now=Values.now();
        try{
            // Due jobs are indexed and represent READY orders not assigned yet, including pending offers.
            var rows=db.queryForList("""
                SELECT lat_cell,lng_cell,SUM(demand) AS demand,SUM(slots) AS slots FROM (
                    SELECT FLOOR(o.pickup_lat/0.025) AS lat_cell,FLOOR(o.pickup_lng/0.025) AS lng_cell,
                        COUNT(*) AS demand, CAST(0 AS BIGINT) AS slots
                    FROM dispatch_jobs j JOIN orders o ON o.id=j.order_id
                    WHERE o.status='READY' AND o.rider_id IS NULL
                    GROUP BY FLOOR(o.pickup_lat/0.025),FLOOR(o.pickup_lng/0.025)
                    UNION ALL
                    SELECT FLOOR(l.lat/0.025) AS lat_cell,FLOOR(l.lng/0.025) AS lng_cell,
                        CAST(0 AS BIGINT) AS demand,SUM(a.capacity-a.load_count) AS slots
                    FROM rider_locations l JOIN actors a ON a.id=l.rider_id
                    WHERE l.seen_at>? AND a.role='RIDER' AND a.capacity>a.load_count
                    GROUP BY FLOOR(l.lat/0.025),FLOOR(l.lng/0.025)
                ) cells GROUP BY lat_cell,lng_cell
                """,now-60000);
            Map<Zone,Pressure> next=new HashMap<>();
            for(var r:rows){
                var key=new Zone(((Number)r.get("lat_cell")).intValue(),((Number)r.get("lng_cell")).intValue());
                next.put(key,new Pressure(((Number)r.get("demand")).longValue(),((Number)r.get("slots")).longValue(),now));
            }
            snapshot=new Snapshot(Map.copyOf(next),now);
        }catch(Exception e){
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Surge snapshot refresh failed; using last fresh snapshot",e);
        }
    }
    Pressure pressure(double lat,double lng){
        var snap=snapshot;
        if(!enabled||snap.sampledAt()==0||Values.now()-snap.sampledAt()>STALE_MS)return NORMAL;
        return snap.zones().getOrDefault(zone(lat,lng),new Pressure(0,0,snap.sampledAt()));
    }
    Map<String,Object> view(Values.Point point){
        var p=pressure(point.lat(),point.lng());var z=zone(point.lat(),point.lng());
        return Map.of("enabled",enabled,"zone",z.latCell()+":"+z.lngCell(),
            "demand",p.demand(),"available_slots",p.availableSlots(),"pressure",p.ratio(),
            "tier",p.tier(),"priority_boost_ms",p.boostMs(),"batch_bonus_km",p.batchBonus(),
            "sampled_at",p.sampledAt(),"fresh",p.sampledAt()>0);
    }
}
