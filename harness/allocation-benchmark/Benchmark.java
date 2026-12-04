import java.util.*;
import com.sahaaya.allocation.Allocator;
import com.sahaaya.allocation.Allocator.Position;

class Benchmark {
    static final Random random=new Random(42017);
    static int orders, greedySplit, optimizedSplit, bounded, greedyShip, optimizedShip;
    static long greedyDistance, optimizedDistance, elapsed;

    static void run(int[][] capacity,int[] demand,int budget) {
        var remaining=demand.clone();
        var snapshot=new ArrayList<Position>();
        for(int n=0;n<capacity.length;n++) for(int s=0;s<demand.length;s++) {
            int held=Math.min(remaining[s],capacity[n][s]);
            remaining[s]-=held;
            snapshot.add(new Position(s,n,2+capacity[n][s]-held,2,held,1+n/2));
        }
        if(Arrays.stream(remaining).sum()!=0) throw new AssertionError("Invalid fixture");
        var allocator=new Allocator(snapshot);
        long start=System.nanoTime();
        var result=allocator.optimize(budget);
        elapsed+=System.nanoTime()-start;
        var plan=result.selected();
        var actual=new int[demand.length];
        for(var pick:plan.lines()) {
            if(pick.quantity()<=0 || pick.quantity()>capacity[(int)pick.node()][(int)pick.sku()])
                throw new AssertionError("Capacity");
            actual[(int)pick.sku()]+=pick.quantity();
        }
        if(!Arrays.equals(actual,demand)||plan.compareTo(result.greedy())>0||plan.compareTo(result.provisional())>0)
            throw new AssertionError("Infeasible or inferior incumbent");
        if(!result.exhausted() && capacity.length<16) {
            int best=Integer.MAX_VALUE;
            long metres=Long.MAX_VALUE;
            for(int mask=1;mask<(1<<capacity.length);mask++) {
                int[] supplied=new int[demand.length];
                int count=Integer.bitCount(mask);
                long distance=0;
                for(int n=0;n<capacity.length;n++) if((mask&(1<<n))!=0) {
                    distance+=1+n/2;
                    for(int s=0;s<demand.length;s++) supplied[s]+=capacity[n][s];
                }
                boolean covers=true;
                for(int s=0;s<demand.length;s++) covers &= supplied[s]>=demand[s];
                if(covers && (count<best || count==best && distance<metres)) { best=count; metres=distance; }
            }
            if(best!=plan.nodes().size()||metres!=plan.metres()) throw new AssertionError("Oracle mismatch");
        }
        orders++;
        if(result.exhausted()) bounded++;
        greedyShip+=result.greedy().nodes().size();
        optimizedShip+=plan.nodes().size();
        greedyDistance+=result.greedy().metres();
        optimizedDistance+=plan.metres();
        if(result.greedy().nodes().size()>1) greedySplit++;
        if(plan.nodes().size()>1) optimizedSplit++;
    }
    public static void main(String[] args) {
        // Two nearby stores stock separate items. The farther warehouse can ship both together.
        run(new int[][]{{1,0},{0,1},{1,1}},new int[]{1,1},200);
        run(new int[][]{{1,1},{3,1},{2,3}},new int[]{5,3},200);
        run(new int[][]{{1},{1},{1}},new int[]{2},1);
        for(int i=0;i<250;i++) {
            int[][] caps=new int[8][3]; int[] demand={4,3,5};
            for(int[] row:caps) for(int s=0;s<3;s++) row[s]=random.nextInt(7);
            for(int s=0;s<3;s++) {
                int sum=0; for(int[] row:caps) sum+=row[s];
                caps[7][s]+=Math.max(0,demand[s]-sum);
            }
            run(caps,demand,2000);
        }
        int[][] large=new int[205][5];
        for(int i=0;i<205;i++) large[i][i%5]=1+i%4;
        run(large,new int[]{5,4,3,2,1},200);
        if(greedySplit<=optimizedSplit || bounded==0) throw new AssertionError("Benchmark acceptance failed");
        System.out.printf("orders=%d split=%d/%d shipments=%d/%d metres=%d/%d bounded=%d failures=0 meanMicros=%.1f%n",
                orders,greedySplit,optimizedSplit,greedyShip,optimizedShip,greedyDistance,optimizedDistance,bounded,elapsed/1000.0/orders);
    }
}
