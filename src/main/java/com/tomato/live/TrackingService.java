package com.tomato.live;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
class TrackingService {
    final JdbcTemplate db;final OrderService orders;
    final ConcurrentMap<String,Subscription> subscriptions=new ConcurrentHashMap<>();
    record Subscription(String orderId,SseEmitter emitter,java.util.concurrent.atomic.AtomicReference<Map<String,Object>> last){}
    TrackingService(JdbcTemplate db,OrderService orders){this.db=db;this.orders=orders;}
    Map<String,Object> snapshot(String id){
        var o=orders.raw(id);Map<String,Object> out=new LinkedHashMap<>();
        String status=DispatchService.s(o,"status"),rider=DispatchService.s(o,"rider_id");
        out.put("order_id",id);out.put("status",status);out.put("rider_id",rider);out.put("paid",o.get("paid"));
        out.put("updated_at",o.get("updated_at"));out.put("eta_seconds",null);
        if(status.equals("DELIVERED")){out.put("eta_seconds",0);out.put("rider_online",false);return out;}
        if(status.equals("CANCELLED")){out.put("rider_online",false);return out;}
        if(rider==null){out.put("rider_online",false);return out;}
        var locs=db.queryForList("SELECT * FROM rider_locations WHERE rider_id=?",rider);
        if(locs.isEmpty()){out.put("rider_online",false);return out;}
        var loc=locs.getFirst();double lat=DispatchService.d(loc,"lat"),lng=DispatchService.d(loc,"lng");
        long seen=DispatchService.l(loc,"seen_at");
        boolean online=seen>Values.now()-60000;out.put("rider_online",online);
        out.put("location",Map.of("lat",lat,"lng",lng,"seen_at",seen));
        out.put("lat",lat);out.put("lng",lng);
        if(online){
            var position=new Values.Point(lat,lng);
            var pickup=new Values.Point(DispatchService.d(o,"pickup_lat"),DispatchService.d(o,"pickup_lng"));
            var drop=new Values.Point(DispatchService.d(o,"drop_lat"),DispatchService.d(o,"drop_lng"));
            double km=status.equals("PICKED_UP")?Values.distance(position,drop):Values.distance(position,pickup)+Values.distance(pickup,drop);
            // 22 km/h, 25% road detour, 90 seconds pickup handling. Not navigation-grade.
            out.put("eta_seconds",Math.max(15,Math.round(km*1.25/22*3600)+(status.equals("PICKED_UP")?0:90)));
        }
        return out;
    }
    SseEmitter subscribe(Auth.Actor a,String orderId){
        orders.get(a,orderId);
        if(subscriptions.size()>=5000)throw new ApiException(503,"STREAM_CAPACITY","Tracking connections at capacity");
        var emitter=new SseEmitter(30*60*1000L);String key=Values.id();
        var sub=new Subscription(orderId,emitter,new java.util.concurrent.atomic.AtomicReference<>());
        var initial=snapshot(orderId);
        emitter.onCompletion(()->subscriptions.remove(key,sub));
        emitter.onTimeout(()->{if(subscriptions.remove(key,sub))emitter.complete();});
        emitter.onError(e->subscriptions.remove(key,sub));
        subscriptions.put(key,sub);
        send(key,sub,initial,true);
        return emitter;
    }
    @Scheduled(fixedDelay=1000)
    void tick(){
        Map<String,Map<String,Object>> snapshots=new HashMap<>();
        for(var e:subscriptions.entrySet()){
            try{var state=snapshots.computeIfAbsent(e.getValue().orderId(),this::snapshot);send(e.getKey(),e.getValue(),state,false);}
            catch(Exception ex){
                var sub=e.getValue();
                if(subscriptions.remove(e.getKey(),sub))sub.emitter().completeWithError(ex);
            }
        }
    }
    void send(String key,Subscription s,Map<String,Object> data,boolean initial){
        if(subscriptions.get(key)!=s)return;
        try{
            if(initial||!data.equals(s.last().get())){
                s.emitter().send(SseEmitter.event().name("tracking").data(data));s.last().set(data);
            }else if(Values.now()/1000%15==0)s.emitter().send(SseEmitter.event().comment("heartbeat"));
        }catch(IOException disconnected){
            // Socket already failed. A second complete/flush can produce another async error.
            subscriptions.remove(key,s);
        }catch(RuntimeException e){
            if(subscriptions.remove(key,s))s.emitter().completeWithError(e);
        }
    }
}
