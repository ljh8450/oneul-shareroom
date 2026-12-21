package com.oneul.shareroom.notice.web;

import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.*;

class NoticeBoundaryTest {
    @Test
    void b16UniqueRecipientsAreOnlyAllowedForSelectedAudience() {
        var json = new ObjectMapper();
        for(String audience:new String[]{"SELECTED","TEAM"}) {
            for(int n:new int[]{0,1,99,100,101,2}) {
                var input=json.createObjectNode().put("title","공지").put("body","안내")
                        .put("audience",audience).putNull("sourceMessageId").putNull("deliverAt");
                var ids=input.putArray("membershipIds");
                for(int i=0;i<n;i++) ids.add(new UUID(0,n==2?1:i+1).toString());
                boolean valid=audience.equals("TEAM")?n==0:n>0 && n<=100 && n!=2;
                if (valid) assertThat(NoticeInputs.parseCompose(input)).isNotNull();
                else assertThatThrownBy(() -> NoticeInputs.parseCompose(input)).isInstanceOf(ApiFailure.class);
            }
        }
    }
}
