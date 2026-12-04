package com.sahaaya.allocation;

import java.util.*;

/** One instance owns one immutable planning snapshot. Distances are whole metres. */
public final class Allocator {
    public record Position(long sku, long node, int available, int safety, int owned, long metres) {
        int capacity() { return Math.addExact(available - safety, owned); }
    }
    public record Pick(long sku, long node, int quantity) {}
    public record Plan(List<Pick> lines, List<Long> nodes, long metres) implements Comparable<Plan> {
        public int compareTo(Plan other) {
            int c = Integer.compare(nodes.size(), other.nodes.size());
            if (c == 0) c = Long.compare(metres, other.metres);
            for (int i=0; c==0 && i<nodes.size(); i++) c = Long.compare(nodes.get(i), other.nodes.get(i));
            return c;
        }
    }
    public record Decision(Plan selected, Plan greedy, Plan provisional, int states, boolean exhausted,
                           String strategy, Map<Long,Integer> demand, List<Position> snapshot) {}
    private final List<Position> rows;
    private final Map<Long,Integer> demand = new TreeMap<>();
    private final Map<Long,Long> distances = new HashMap<>();
    private final List<Long> nodes;
    private final Map<Long,List<Position>> positions = new HashMap<>();
    private final Plan provisional;

    public Allocator(List<Position> snapshot) {
        rows = List.copyOf(snapshot);
        var held = new ArrayList<Pick>();
        for (var p : rows) {
            if (p.owned>0) {
                demand.merge(p.sku,p.owned,Math::addExact);
                held.add(new Pick(p.sku,p.node,p.owned));
            }
            if (p.capacity()>0) {
                positions.computeIfAbsent(p.node,k->new ArrayList<>()).add(p);
                distances.put(p.node,p.metres);
            }
        }
        nodes = distances.keySet().stream().sorted(Comparator.<Long>comparingLong(distances::get)
                .thenComparingLong(Long::longValue)).toList();
        provisional = plan(held);
    }

    private Plan plan(List<Pick> lines) {
        var used = lines.stream().map(Pick::node).distinct().sorted().toList();
        return new Plan(lines.stream().sorted(Comparator.comparingLong(Pick::sku).thenComparingLong(Pick::node)).toList(),
                used,used.stream().mapToLong(distances::get).sum());
    }

    private Plan assign(List<Long> chosen) {
        var remaining = new HashMap<>(demand);
        var lines = new ArrayList<Pick>();
        for (long node : chosen) for (var p : positions.get(node)) {
            int q = Math.min(remaining.getOrDefault(p.sku,0),p.capacity());
            if (q>0) {
                lines.add(new Pick(p.sku,node,q));
                remaining.put(p.sku,remaining.get(p.sku)-q);
            }
        }
        return remaining.values().stream().allMatch(q->q==0) ? plan(lines) : null;
    }

    public Plan greedy() { return assign(nodes); }

    public Decision optimize(int budget) {
        if (budget < 1 || demand.isEmpty()) throw new IllegalArgumentException("Empty demand or search budget");
        var greedy = greedy();
        for (long node : nodes) {
            var single = assign(List.of(node));
            if (single!=null) return new Decision(single,greedy,provisional,0,false,"SINGLE_NODE",demand,rows);
        }
        var search = new Search(budget, greedy.compareTo(provisional)<0 ? greedy : provisional);
        search.visit(0,new ArrayList<>(),0);
        return new Decision(search.best,greedy,provisional,search.states,search.exhausted,"BRANCH_AND_BOUND",demand,rows);
    }

    private final class Search {
        final int limit;
        Plan best;
        int states;
        boolean exhausted;
        Search(int limit, Plan incumbent) { this.limit=limit; best=incumbent; }

        void visit(int start,List<Long> chosen,long metres) {
            if (states==limit) { exhausted=true; return; }
            states++;
            var candidate = assign(chosen);
            if (candidate!=null) {
                if (candidate.compareTo(best)<0) best=candidate;
                return;
            }
            if (chosen.size()>=best.nodes.size() || start==nodes.size()) return;
            var possible = new ArrayList<>(chosen);
            possible.addAll(nodes.subList(start,nodes.size()));
            if (assign(possible)==null) return;
            for (int i=start;i<nodes.size() && !exhausted;i++) {
                long node=nodes.get(i);
                long next=metres+distances.get(node);
                // Each minimal feasible set uses every member; redundant sets have smaller representatives.
                if (chosen.size()+1==best.nodes.size() && next>best.metres) break;
                chosen.add(node);
                visit(i+1,chosen,next);
                chosen.removeLast();
            }
        }
    }

    public static long distance(double lat,double lon,double otherLat,double otherLon) {
        double a=StrictMath.pow(StrictMath.sin(StrictMath.toRadians(otherLat-lat)/2),2)
                +StrictMath.cos(StrictMath.toRadians(lat))*StrictMath.cos(StrictMath.toRadians(otherLat))
                *StrictMath.pow(StrictMath.sin(StrictMath.toRadians(otherLon-lon)/2),2);
        return Math.round(12_742_000*StrictMath.asin(StrictMath.sqrt(Math.min(1,a))));
    }
}
