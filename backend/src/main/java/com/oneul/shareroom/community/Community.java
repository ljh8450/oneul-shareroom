package com.oneul.shareroom.community;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

final class Community {
    private Community() {}
    enum Kind { FRIEND, TEAM }
    enum Topic { LANGUAGE, CODING, EXAM, CAREER, READING, GENERAL }
    enum Slot { MORNING, AFTERNOON, EVENING, FLEXIBLE }
    enum Rhythm { DAILY, WEEKDAY, WEEKEND, WEEKLY }
    enum Style { FOCUS, CHECKIN, REVIEW, QUESTION }
    enum Intent { ROUTINE, MOTIVATION, LEARN }
    enum Flag { HIDE, SPAM, IMPERSONATION, UNSAFE }
    enum Action { APPLY, CLOSE, FLAG, BLOCK }
    enum Decision { APPROVE, DECLINE, WITHDRAW, JOIN, BLOCK }

    record Draft(Kind kind, Topic topic, Slot slot, Rhythm rhythm, Style style, UUID teamId) {}
    record Change(Action action, Intent intent, Flag reason) {}
    record Filter(Kind kind, Topic topic, Slot slot, int page) {}

    // The feed must never contain a user, team, membership or invitation identifier.
    record Post(UUID id, String kind, String topic, String slot, String rhythm, String style, Instant expiresAt) {}
    record Team(UUID id, String name) {}
    record Owned(Post post, String teamName) {}
    record Application(UUID id, Post post, String intent, String status, String displayName, String teamName) {}
    record Block(UUID id, Instant createdAt) {}
    record Board(List<Post> posts, boolean more, List<Owned> mine, List<Application> received,
                 List<Application> sent, List<Team> teams, List<Block> blocks) {}
    record Result(UUID destination) {}
}
