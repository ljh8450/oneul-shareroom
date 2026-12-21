package com.oneul.shareroom.auth;

import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SessionDeckTest {
    @Test void sparseRegressionStartsExactlyOneHundredOfEachWriteJourney() {
        int[] counts = new int[4];
        for (int seat=0;seat<400;seat++) {
            var action=SessionDeck.sparse(seat);
            int card=action.card();
            assertThat(action.actor()).isZero();
            assertThat(action.pack()).isEqualTo(seat/4);
            if (card>=35 && card<55) counts[card%2==1?0:1]++;
            if (card==90) counts[2]++;
            if (card>90 && card<95) counts[3]++;
        }
        assertThat(counts).containsExactly(100,100,100,100);
    }

    @Test void allCardsRunOnAuthorizedSessionsWithoutLosingTheRequestedMix() {
        for (int clients:List.of(5,20,50)) for (boolean hot:List.of(false,true)) {
            var deck=new SessionDeck(clients,hot);
            var repeat=new SessionDeck(clients,hot);
            var seen=new HashSet<Integer>();
            int focused=0,total=0;
            assertThat(deck.actors()).hasSize(clients).doesNotHaveDuplicates();
            for (int lane=0;lane<clients;lane++) for (int slot=0;slot<100;slot++) {
                var action=deck.get(lane,slot);
                assertThat(action).isEqualTo(repeat.get(lane,slot));
                int card=action.card(),n=action.actor();
                assertThat(n).isEqualTo(deck.actors().get(lane));
                assertThat(seen.add(action.pack()*100+card)).isTrue();
                if (card>=98) assertThat(n).isBetween(1,100);
                if (card>=35 && card<55 && card%2==0) assertThat(n).isGreaterThan(100);
                if ((card>=55 && card<80) || (card>=90 && card<95)) {
                    int t=SessionDeck.team(n,hot && SessionDeck.focuses(action.pack(),card));
                    int first=t==150 ? 51 : t<=80 ? 2*t-1 : 161+(t-81)*5;
                    int seats=t==150 ? 30 : t<=80 ? 2 : 5;
                    assertThat(n).isBetween(first,first+seats-1);
                    if (card>=90) assertThat(n==first).isEqualTo(card==90);
                    if (t==150) focused++;
                    total++;
                }
            }
            assertThat(seen).hasSize(100*clients);
            assertThat(total).isEqualTo(30*clients);
            assertThat(focused).isEqualTo(hot ? 24*clients : 0);
        }
    }
}
