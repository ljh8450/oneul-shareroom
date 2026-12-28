package com.oneul.shareroom.community;

import java.util.UUID;
import java.util.concurrent.Executors;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.community.Community.*;
import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Testcontainers
@DirtiesContext
@SpringBootTest(properties = {"google.client.id=false","shareroom.notices.scheduler.enabled=false",
        "spring.session.jdbc.cleanup-cron=-"})
class CommunityIntegrationTest {
    @Container @ServiceConnection static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    @Autowired CommunityController controller;
    @Autowired CommunityService service;
    @Autowired CommunityRead read;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;

    @Test
    void accountConsentAndStructuredFieldsAreRequired() {
        var user = mock(AccountOidcUser.class);
        var me = account("작성자");
        when(user.getAccountId()).thenReturn(me);
        var request = new MockHttpServletRequest();
        denied(() -> controller.browse(user, request, null, null, null, 0));
        request.addHeader("X-Expected-Account", me.toString());
        var body = json.createObjectNode().put("kind","FRIEND").put("topic","CODING").put("slot","EVENING")
                .put("rhythm","WEEKDAY").put("style","FOCUS").put("agree", false);
        denied(() -> controller.publish(user, request, randomUUID().toString(), body));
        body.put("agree", true).put("note","연락처");
        denied(() -> controller.publish(user, request, randomUUID().toString(), body));
        body.remove("note");
        var key = randomUUID().toString();
        controller.publish(user, request, key, body);
        controller.publish(user, request, key, body);
        assertThat(board(me).mine()).hasSize(1);
        assertThat(controller.browse(user, request,null,null,null,0).getHeaders().getCacheControl())
                .contains("private","no-store");
        request.addHeader("X-Expected-Account", randomUUID().toString());
        denied(() -> controller.browse(user, request, null, null, null, 0));
    }

    @Test
    void friendNeedsThreeDecisionsAndCannotBeReplayedAfterRemoval() throws Exception {
        var owner = account("작성자A");
        var peer = account("신청자B");
        var other = account("다른사람C");
        var post = publish(owner, null);
        assertThat(board(owner).posts()).extracting(Post::id).doesNotContain(post);
        assertThat(board(peer).posts()).extracting(Post::id).contains(post);
        assertThat(read.board(peer, new Filter(null, Topic.EXAM, null, 0)).posts()).extracting(Post::id).doesNotContain(post);
        assertThat(read.board(peer, new Filter(null, null, Slot.MORNING, 0)).posts()).extracting(Post::id).doesNotContain(post);
        denied(() -> apply(owner, post));
        var id = apply(peer, post);
        denied(() -> apply(peer, post));
        assertThat(board(owner).received().getFirst().displayName()).isEqualTo("신청자B");
        assertThat(board(peer).sent().getFirst().displayName()).isNull();
        assertThat(json.writeValueAsString(board(other))).doesNotContain("작성자A","신청자B",id.toString(),
                owner.toString(),peer.toString());
        denied(() -> decide(other,id,Decision.APPROVE));
        denied(() -> decide(peer,id,Decision.APPROVE));
        denied(() -> decide(peer,id,Decision.JOIN));
        decide(owner,id,Decision.APPROVE);
        assertThat(board(peer).sent().getFirst().displayName()).isEqualTo("작성자A");
        assertThat(count("SELECT count(*) FROM friendships WHERE sender=?",peer)).isZero();
        var key = randomUUID();
        var friendship = service.decide(peer,key,id,Decision.JOIN).destination();
        assertThat(count("SELECT count(*) FROM friendships WHERE id=? AND accepted_at IS NOT NULL",friendship)).isOne();
        assertThat(count("SELECT count(*) FROM interaction_inbox WHERE friendship_id=?",friendship)).isZero();
        assertThat(count("SELECT count(*) FROM study_shares WHERE friendship_id=?",friendship)).isZero();
        db.update("UPDATE friendships SET ended_at=now() WHERE id=?", friendship);
        assertThat(service.decide(peer,key,id,Decision.JOIN).destination()).isNull();
        denied(() -> decide(peer,id,Decision.JOIN));
        assertThat(count("SELECT count(*) FROM friendships WHERE sender=? AND ended_at IS NULL",peer)).isZero();
    }

    @Test
    void onlyLeaderCanRecruitAndOnlyTheApplicantCanActivateAMember() {
        var owner = account("팀장");
        var peer = account("신청인");
        var team = team(owner);
        denied(() -> publish(peer,team));
        var post = publish(owner,team);
        assertThat(json.writeValueAsString(board(peer))).doesNotContain("팀명",team.toString(),owner.toString());
        var id = apply(peer, post);
        decide(owner,id,Decision.APPROVE);
        assertThat(board(peer).sent().getFirst().teamName()).isEqualTo("팀명");
        denied(() -> decide(owner,id,Decision.JOIN));
        assertThat(count("SELECT count(*) FROM memberships WHERE account_id=?",peer)).isZero();
        assertThat(decide(peer,id,Decision.JOIN).destination()).isEqualTo(team);
        assertThat(count("SELECT count(*) FROM memberships WHERE account_id=? AND role='MEMBER'",peer)).isOne();
        assertThat(count("SELECT count(*) FROM invitations WHERE team_id=?",team)).isZero();
        db.update("UPDATE memberships SET revoked_at=now() WHERE account_id=?",peer);
        denied(() -> decide(peer,id,Decision.JOIN));
        service.change(owner,randomUUID(),post,new Change(Action.CLOSE,null,null));
        var other = publish(owner,team);
        denied(() -> apply(peer,other));
    }

    @Test
    void changingLeaderClosesPostPermanentlyAndExpiredPostsRejectLateActions() {
        var owner = account("대표");
        var peer = account("학생");
        var team = team(owner);
        var id = apply(peer,publish(owner,team));
        decide(owner,id,Decision.APPROVE);
        db.update("UPDATE memberships SET role='MEMBER' WHERE account_id=?",owner);
        db.update("UPDATE memberships SET role='LEADER' WHERE account_id=?",owner);
        denied(() -> decide(peer,id,Decision.JOIN));
        assertThat(board(peer).sent()).isEmpty();
        var post = publish(owner,team);
        var pending = apply(peer,post);
        db.update("UPDATE community_posts SET created_at=now()-interval '8 days', expires_at=now()-interval '1 day' WHERE id=?",post);
        denied(() -> decide(owner,pending,Decision.APPROVE));
        assertThat(board(owner).mine()).isEmpty();
        assertThat(publish(owner,team)).isNotEqualTo(post);
    }

    @Test
    void hideReportBlockAndAccountErasureRespectTheirScopes() {
        var owner = account("주인");
        var peer = account("참여");
        var other = account("신고");
        var post = publish(owner,null);
        var reverse = publish(peer,null);
        var id = apply(peer,post);
        decide(owner,id,Decision.APPROVE);
        decide(owner,id,Decision.BLOCK);
        assertThat(board(owner).posts()).extracting(Post::id).doesNotContain(reverse);
        assertThat(board(peer).sent()).isEmpty();
        denied(() -> decide(peer,id,Decision.JOIN));
        denied(() -> apply(owner,reverse));
        var block = board(owner).blocks().getFirst().id();
        denied(() -> service.unblock(peer,randomUUID(),block));
        service.unblock(owner,randomUUID(),block);
        denied(() -> decide(peer,id,Decision.JOIN));
        assertThat(board(owner).posts()).extracting(Post::id).contains(reverse);
        service.change(owner,randomUUID(),reverse,new Change(Action.FLAG,null,Flag.HIDE));
        assertThat(count("SELECT count(*) FROM support_tickets WHERE requester_id=?",owner)).isZero();
        service.change(other,randomUUID(),post,new Change(Action.FLAG,null,Flag.SPAM));
        assertThat(count("SELECT count(*) FROM support_tickets WHERE requester_id=?",other)).isOne();
        assertThat(board(other).posts()).extracting(Post::id).doesNotContain(post);
        denied(() -> apply(other,post));
        db.update("UPDATE accounts SET deleted_at=now() WHERE id=?",owner);
        assertThat(count("SELECT count(*) FROM community_posts WHERE owner_id=?",owner)).isZero();
        assertThat(count("SELECT count(*) FROM community_applications WHERE post_id=?",post)).isZero();
        assertThat(count("SELECT count(*) FROM community_flags WHERE reporter_id=?",owner)).isZero();
    }

    @Test
    void withdrawalDeclineCloseAndConcurrentFinalDecisionsAreFinal() throws Exception {
        var owner = account("사람");
        var peer = account("신청");
        var post = publish(owner,null);
        var id = apply(peer,post);
        decide(peer,id,Decision.WITHDRAW);
        denied(() -> decide(owner,id,Decision.APPROVE));
        var second = apply(account("신청2"),post);
        decide(owner,second,Decision.DECLINE);
        denied(() -> decide(owner,second,Decision.APPROVE));
        var third = apply(account("신청3"),post);
        denied(() -> service.change(peer,randomUUID(),post,new Change(Action.CLOSE,null,null)));
        service.change(owner,randomUUID(),post,new Change(Action.CLOSE,null,null));
        denied(() -> decide(owner,third,Decision.APPROVE));
        var retry = apply(peer,publish(owner,null));
        decide(owner,retry,Decision.APPROVE);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var calls = java.util.stream.IntStream.range(0,2).mapToObj(i -> workers.submit(() -> {
                try { decide(peer,retry,Decision.JOIN); return 1; }
                catch (ApiFailure expected) { return 0; }
            })).toList();
            assertThat(calls.getFirst().get() + calls.getLast().get()).isOne();
        }
        assertThat(count("SELECT count(*) FROM friendships WHERE sender=?",peer)).isOne();
    }

    private static void denied(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOf(ApiFailure.class);
    }
    private int count(String sql, UUID actor) { return db.queryForObject(sql,Integer.class,actor); }
    private Board board(UUID actor) { return read.board(actor, new Filter(null,null,null,0)); }
    private UUID account(String name) {
        UUID id = randomUUID();
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES (?,'community',?,?)",id,id.toString(),name);
        return id;
    }
    private UUID team(UUID owner) {
        var id = randomUUID();
        db.update("INSERT INTO teams(id,name) VALUES (?,'팀명')",id);
        db.update("INSERT INTO memberships(id,team_id,account_id,role,joined_at) VALUES (?,?,?,'LEADER',now())",randomUUID(),id,owner);
        return id;
    }
    private UUID publish(UUID owner, UUID team) {
        service.publish(owner,randomUUID(),new Draft(team == null ? Kind.FRIEND : Kind.TEAM,Topic.CODING,
                Slot.EVENING,Rhythm.WEEKDAY,Style.FOCUS,team));
        return board(owner).mine().getFirst().post().id();
    }
    private UUID apply(UUID actor, UUID post) {
        service.change(actor,randomUUID(),post,new Change(Action.APPLY,Intent.LEARN,null));
        return board(actor).sent().getFirst().id();
    }
    private Result decide(UUID actor, UUID id, Decision action) { return service.decide(actor,randomUUID(),id,action); }
}
