package com.oneul.shareroom.auth;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

import static com.oneul.shareroom.auth.ServiceReliabilityTest.SEED;

/** One cookie jar per closed-loop client, including while a request is waiting. */
final class SessionDeck {
    record Action(int actor, int pack, int card) {}
    private record Card(int pack, int index, List<Integer> lanes) {}

    private final List<List<Action>> assignments = new ArrayList<>();
    private final List<Integer> actors = new ArrayList<>();

    SessionDeck(int clients, boolean hot) {
        if (clients == 0) return;
        int largeTeam = switch (clients) {
            case 5 -> 2;
            case 20 -> 10;
            case 50 -> 30;
            default -> throw new IllegalArgumentException("Unknown session count");
        };
        for (int i=0;i<largeTeam;i++) actors.add(51+i);
        for (int i=0;i<clients-largeTeam-(clients/15+1);i++) actors.add(161+i);
        actors.addAll(List.of(999,891,997,779).subList(0,clients-actors.size()));
        for (int i=0;i<clients;i++) assignments.add(new ArrayList<>());
        var cards=new ArrayList<Card>();
        var random=new Random(SEED);
        for (int pack=0;pack<clients;pack++) {
            for (int card=0;card<100;card++) {
                var lanes=new ArrayList<Integer>();
                for (int lane=0;lane<clients;lane++)
                    if (allowed(actors.get(lane),card,hot && focuses(pack,card))) lanes.add(lane);
                Collections.shuffle(lanes,random);
                cards.add(new Card(pack,card,lanes));
            }
        }
        // Schedule restricted roles first, then fill each user's deck with general actions.
        cards.sort(Comparator.comparingInt(c -> c.lanes.size()));
        for (var card:cards) {
            int lane=card.lanes.stream().min(Comparator.comparingInt(i -> assignments.get(i).size())).orElseThrow();
            assignments.get(lane).add(new Action(actors.get(lane),card.pack,card.index));
        }
        for (var list:assignments) {
            if (list.size()!=100) throw new IllegalStateException("Unbalanced client assignment");
            Collections.shuffle(list,random);
        }
    }

    static int team(int n, boolean focus) {
        return focus ? 150 : n<=100 ? (n+1)/2 : 81+(n-161)/5;
    }

    static boolean focuses(int pack, int card) {
        return (card+pack)%5!=0;
    }

    // A separate sparse-route regression. Every four starts visit each type once.
    static Action sparse(int seat) {
        int cycle=seat/4;
        int card=switch (seat%4) {
            case 0 -> 35+2*(cycle%10); // create, then read
            case 1 -> 36+2*(cycle%10); // read, edit, read
            case 2 -> 90;              // meeting read, leader edit
            default -> 91+cycle%4;     // assignee capture, edit
        };
        return new Action(0,cycle,card);
    }

    private static boolean allowed(int n, int card, boolean focus) {
        if (card>=98) return n<=100;
        if (card>=35 && card<55 && card%2==0) return n>100;
        if (card<55 || (card>=80 && card<90) || card>=95) return true;
        if (n>200 || (focus && n>100)) return false;
        if (card<80) return true;
        boolean leader=focus ? n==51 : n<=100 ? n%2==1 : (n-161)%5==0;
        return card==90 ? leader : !leader;
    }

    List<Integer> actors() { return List.copyOf(actors); }

    Action get(int lane,int offset) {
        return assignments.get(lane).get(offset%100);
    }
}
