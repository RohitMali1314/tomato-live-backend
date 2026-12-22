package com.tomato.live;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ActorService {
    final JdbcTemplate db;final Auth auth;final boolean eval;final String adminKey;
    ActorService(JdbcTemplate db,Auth auth,@Value("${tomato.eval-enabled}")boolean eval,@Value("${tomato.admin-key}")String adminKey){this.db=db;this.auth=auth;this.eval=eval;this.adminKey=adminKey;}
    Map<String,Object> create(String role,Values.Point point,int capacity){
        String id=Values.id();
        db.update("INSERT INTO actors(id,role,lat,lng,capacity) VALUES (?,?,?,?,?)",id,role,point.lat(),point.lng(),capacity);
        Map<String,Object> result=new LinkedHashMap<>();result.put("id",id);result.put("token",auth.issue(id,role));
        if(role.equals("RIDER")){
            db.update("INSERT INTO rider_locations(rider_id,lat,lng,seen_at) VALUES (?,?,?,?)",id,point.lat(),point.lng(),Values.now());
            result.put("capacity",capacity);
        }return result;
    }
    @Transactional
    public Map<String,Object> seed(Map<String,Object> input){
        if(!eval)throw ApiException.missing("Endpoint not found");
        var near=Values.point(Values.map(input.get("near")));
        int cap=Values.integer(input.getOrDefault("rider_capacity",2),1,10,"rider_capacity");
        Map<String,Object> result=new LinkedHashMap<>();
        List<Object[]> actorRows=new ArrayList<>(), locationRows=new ArrayList<>();
        long now=Values.now();
        for(String kind:List.of("riders","restaurants","customers")){
            int n=Values.integer(input.getOrDefault(kind,0),0,1000,kind);
            String role=kind.substring(0,kind.length()-1).toUpperCase(Locale.ROOT);
            List<Map<String,Object>> list=new ArrayList<>();
            for(int i=0;i<n;i++){
                double offset=role.equals("RIDER")?i*0.00001:role.equals("CUSTOMER")?0.003:0;
                double lat=Math.max(-90,Math.min(90,near.lat()+offset));
                String id=Values.id();int capacity=role.equals("RIDER")?cap:0;
                actorRows.add(new Object[]{id,role,lat,near.lng(),capacity});
                Map<String,Object> actor=new LinkedHashMap<>();
                actor.put("id",id);actor.put("token",auth.issue(id,role));
                if(role.equals("RIDER")){
                    locationRows.add(new Object[]{id,lat,near.lng(),now});actor.put("capacity",capacity);
                }
                list.add(actor);
            }
            result.put(kind,list);
        }
        if(!actorRows.isEmpty())db.batchUpdate("INSERT INTO actors(id,role,lat,lng,capacity) VALUES (?,?,?,?,?)",actorRows);
        if(!locationRows.isEmpty())db.batchUpdate("INSERT INTO rider_locations(rider_id,lat,lng,seen_at) VALUES (?,?,?,?)",locationRows);
        return result;
    }
    @Transactional
    public Map<String,Object> admin(String key){
        if(adminKey.length()<24||key==null||!MessageDigest.isEqual(adminKey.getBytes(StandardCharsets.UTF_8),key.getBytes(StandardCharsets.UTF_8)))throw ApiException.forbidden();
        return create("ADMIN",new Values.Point(0,0),0);
    }
    @Transactional
    public Map<String,Object> provision(Map<String,Object> in){
        String role=Values.str(in,"role").toUpperCase(Locale.ROOT);
        if(!Set.of("CUSTOMER","RESTAURANT","RIDER").contains(role))throw ApiException.bad("Invalid provisioned role");
        int cap=role.equals("RIDER")?Values.integer(in.getOrDefault("capacity",2),1,10,"capacity"):0;
        return create(role,Values.point(Values.map(in.get("near"))),cap);
    }
    Map<String,Object> location(String rider,Map<String,Object> in){
        var point=Values.point(in);long now=Values.now();
        int updated=db.update("UPDATE rider_locations SET lat=?,lng=?,seen_at=? WHERE rider_id=? AND seen_at<=?",point.lat(),point.lng(),now,rider,now);
        if(updated==0){
            var rows=db.queryForList("SELECT rider_id FROM rider_locations WHERE rider_id=?",rider);
            if(rows.isEmpty())throw ApiException.missing("Rider not found");
        }
        return Map.of("rider_id",rider,"lat",point.lat(),"lng",point.lng(),"seen_at",now,"online",true);
    }
}
