package com.tomato.live;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Two-order exact precedence-constrained route using approximate straight-line distances. */
@Service
class RoutePlanner {
    static final double PICKUP_KM=0.6,DROPOFF_KM=1.4;
    final JdbcTemplate db;
    RoutePlanner(JdbcTemplate db){this.db=db;}
    record Leg(String orderId,String kind,Values.Point point){}
    record Plan(List<Leg> stops,double km){}
    static Values.Point pickup(Map<String,Object> o){return new Values.Point(DispatchService.d(o,"pickup_lat"),DispatchService.d(o,"pickup_lng"));}
    static Values.Point dropoff(Map<String,Object> o){return new Values.Point(DispatchService.d(o,"drop_lat"),DispatchService.d(o,"drop_lng"));}
    static boolean compatible(Map<String,Object> a,Map<String,Object> b){
        return Values.distance(pickup(a),pickup(b))<=PICKUP_KM&&Values.distance(dropoff(a),dropoff(b))<=DROPOFF_KM;
    }
    // PostgreSQL score uses the same Haversine limits. Only called with internal SQL aliases.
    static String compatibleSql(String a,String b){
        return haversineSql(a,"pickup",b,"pickup")+"<="+PICKUP_KM+" AND "+
            haversineSql(a,"drop",b,"drop")+"<="+DROPOFF_KM;
    }
    private static String haversineSql(String a,String f,String b,String g){
        String x=a+"."+f+"_lat",y=a+"."+f+"_lng",u=b+"."+g+"_lat",v=b+"."+g+"_lng";
        return "12742.0*asin(sqrt(LEAST(1.0,GREATEST(0.0,power(sin(radians("+x+"-"+u+")/2),2)"
            +"+cos(radians("+x+"))*cos(radians("+u+"))*power(sin(radians("+y+"-"+v+")/2),2)))))";
    }
    static Plan plan(Values.Point start,List<Map<String,Object>> orders){
        List<Leg> legs=new ArrayList<>();
        for(var o:orders){
            String id=DispatchService.s(o,"id");
            if("READY".equals(o.get("status")))legs.add(new Leg(id,"PICKUP",pickup(o)));
            legs.add(new Leg(id,"DROPOFF",dropoff(o)));
        }
        if(orders.size()<=2)return enumerate(start,legs,new ArrayList<>(),0,new Plan(List.of(),Double.POSITIVE_INFINITY));
        // The required bonus optimizes at most two orders. For larger custom rider capacities,
        // use a bounded nearest feasible stop heuristic, preserving each pickup-before-drop constraint.
        List<Leg> chosen=new ArrayList<>();double km=0;Values.Point at=start;
        while(!legs.isEmpty()){
            Leg next=null;double best=Double.POSITIVE_INFINITY;
            for(Leg l:legs)if(feasible(l,legs)){
                double cost=Values.distance(at,l.point());
                if(cost<best){best=cost;next=l;}
            }
            if(next==null)break;
            chosen.add(next);legs.remove(next);km+=best;at=next.point();
        }
        return new Plan(List.copyOf(chosen),km);
    }
    private static boolean feasible(Leg leg,List<Leg> remaining){
        return !"DROPOFF".equals(leg.kind())||remaining.stream().noneMatch(l->"PICKUP".equals(l.kind())&&l.orderId().equals(leg.orderId()));
    }
    private static Plan enumerate(Values.Point at,List<Leg> remaining,List<Leg> chosen,double km,Plan best){
        if(remaining.isEmpty())return km<best.km()-1e-9?new Plan(List.copyOf(chosen),km):best;
        if(km>best.km())return best;
        for(int i=0;i<remaining.size();i++){
            Leg leg=remaining.get(i);if(!feasible(leg,remaining))continue;
            List<Leg> next=new ArrayList<>(remaining);next.remove(i);
            chosen.add(leg);best=enumerate(leg.point(),next,chosen,km+Values.distance(at,leg.point()),best);chosen.removeLast();
        }
        return best;
    }
    Map<String,Object> view(String rider){
        var loc=db.queryForList("SELECT lat,lng,seen_at FROM rider_locations WHERE rider_id=?",rider);
        if(loc.isEmpty())throw ApiException.missing("Rider not found");
        var current=loc.getFirst();var origin=new Values.Point(DispatchService.d(current,"lat"),DispatchService.d(current,"lng"));
        var orders=db.queryForList("""
            SELECT id,status,pickup_lat,pickup_lng,drop_lat,drop_lng FROM orders
            WHERE rider_id=? AND status IN ('READY','PICKED_UP') ORDER BY assigned_at,id
            """,rider);
        var plan=plan(origin,orders);
        List<Map<String,Object>> stops=new ArrayList<>();
        for(int i=0;i<plan.stops().size();i++){
            var l=plan.stops().get(i);stops.add(Map.of("sequence",i+1,"order_id",l.orderId(),"type",l.kind(),"lat",l.point().lat(),"lng",l.point().lng()));
        }
        boolean compatiblePair=orders.size()==2&&compatible(orders.get(0),orders.get(1));
        return Map.of("rider_id",rider,"active_orders",orders.size(),"batched",compatiblePair,
            "strategy",orders.size()<=2?"EXACT_TWO_ORDER":"GREEDY_MULTI_ORDER",
            "distance_km",Math.round(plan.km()*1000)/1000.0,"stops",stops,
            "location_fresh",DispatchService.l(current,"seen_at")>Values.now()-60000);
    }
}
