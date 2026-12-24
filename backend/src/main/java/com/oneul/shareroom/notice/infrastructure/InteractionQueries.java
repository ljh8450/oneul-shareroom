package com.oneul.shareroom.notice.infrastructure;

public final class InteractionQueries {
    private InteractionQueries() {}

    // Both the inbox and push worker use current_interactions i. A typed message can
    // look exactly like an invitation, so only a server-issued card qualifies.
    public static final String FRIEND_INVITATION = """
            CASE WHEN i.kind='FRIEND' AND i.scope_id=i.friendship_id THEN EXISTS (
                SELECT 1 FROM friend_chat_messages c
                JOIN invitations v ON v.id=c.id AND v.created_by=c.author_id
                WHERE c.id=i.event_id AND c.friendship_id=i.friendship_id
            ) ELSE false END AS invitation
            """;
}
