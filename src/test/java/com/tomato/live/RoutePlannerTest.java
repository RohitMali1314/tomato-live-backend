package com.tomato.live;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RoutePlannerTest {
    Map<String,Object> ready(String id,double dropLat,double dropLng){
        return Map.of("id",id,"status","READY","pickup_lat",19.076,"pickup_lng",72.8777,
            "drop_lat",dropLat,"drop_lng",dropLng);
    }
    @Test void compatiblePairPlannedWithBothPickupsBeforeDrops(){
        var a=ready("a",19.086,72.89);var b=ready("b",19.087,72.891);
        assertThat(RoutePlanner.compatible(a,b)).isTrue();
        var plan=RoutePlanner.plan(new Values.Point(19.076,72.8777),List.of(a,b));
        assertThat(plan.stops()).hasSize(4);
        assertThat(plan.stops().subList(0,2)).allMatch(s->s.kind().equals("PICKUP"));
        assertThat(plan.stops().subList(2,4)).allMatch(s->s.kind().equals("DROPOFF"));
        assertThat(plan.km()).isLessThan(Values.distance(RoutePlanner.pickup(a),RoutePlanner.dropoff(a))+
            Values.distance(RoutePlanner.pickup(b),RoutePlanner.dropoff(b)));
    }
    @Test void distantDropIsNotCompatibleAndPickedUpHasNoPickupStop(){
        var a=ready("a",19.086,72.89);var b=ready("b",19.4,73.2);
        assertThat(RoutePlanner.compatible(a,b)).isFalse();
        var picked=new HashMap<>(a);picked.put("status","PICKED_UP");
        var plan=RoutePlanner.plan(new Values.Point(19.076,72.8777),List.of(picked));
        assertThat(plan.stops()).hasSize(1);
        assertThat(plan.stops().getFirst().kind()).isEqualTo("DROPOFF");
    }
    @Test void surgeHasBoundedPriorityAndBatchBoost(){
        var normal=new SurgeService.Pressure(2,10,1);
        var busy=new SurgeService.Pressure(4,3,1);
        var surge=new SurgeService.Pressure(8,2,1);
        assertThat(normal.tier()).isEqualTo("NORMAL");
        assertThat(busy.tier()).isEqualTo("BUSY");
        assertThat(surge.tier()).isEqualTo("SURGE");
        assertThat(normal.boostMs()).isZero();
        assertThat(surge.boostMs()).isEqualTo(3000);
        assertThat(surge.batchBonus()).isGreaterThan(normal.batchBonus());
    }
}
