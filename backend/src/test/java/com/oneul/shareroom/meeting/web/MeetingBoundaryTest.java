package com.oneul.shareroom.meeting.web;

import java.util.Arrays;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.meeting.domain.AttachmentUpload;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.*;

class MeetingBoundaryTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void b05VersionMustBeAPositiveInt() {
        for (String raw : new String[]{"0","1","2147483647","2147483648","1.5","\"1\"","null","true"}) {
            var value = json.createObjectNode().set("expectedVersion", json.readTree(raw));
            if (raw.equals("1") || raw.equals("2147483647"))
                assertThat(ApiRequest.expectedVersion(value)).isEqualTo(Integer.parseInt(raw));
            else assertThatThrownBy(() -> ApiRequest.expectedVersion(value)).isInstanceOf(ApiFailure.class);
        }
    }

    private ObjectNode meeting(int count) {
        var input = json.createObjectNode().put("title","회의").putNull("startsAt").putNull("callUrl");
        var items = input.putArray("preparations");
        for (int i=0; i<count; i++)
            items.addObject().put("title","준비 "+i).putNull("assigneeMembershipId")
                    .put("dueKind","MEETING_START").putNull("fixedDueAt");
        return input;
    }

    @Test
    void b11PreparationLimit() {
        for (int n : new int[]{0,1,29,30,31}) {
            var input = meeting(n);
            if (n<=30) assertThat(MeetingInputs.parse(input)).isNotNull();
            else assertThatThrownBy(() -> MeetingInputs.parse(input)).isInstanceOf(ApiFailure.class);
        }
    }

    private ObjectNode finalizeInput(String summary,int size,boolean duplicate) {
        var input=json.createObjectNode().put("expectedVersion",1).put("summary",summary);
        var next=meeting(0);
        var ids=next.putArray("materialIds");
        for (int i=0;i<size;i++) ids.add(new UUID(0,duplicate?1:i+1).toString());
        input.set("nextMeeting",next);
        return input;
    }

    @Test
    void b12AndB13SummaryAndUniqueMaterials() {
        for(int n:new int[]{0,1,3999,4000,4001}) {
            var request=finalizeInput(n==0?" ":"😀".repeat(n),0,false);
            if(n==0 || n>4000) assertThatThrownBy(() -> MeetingInputs.parseFinalize(request)).isInstanceOf(ApiFailure.class);
            else assertThat(MeetingInputs.parseFinalize(request)).isNotNull();
        }
        for(int n:new int[]{0,29,30,31,2}) {
            var request=finalizeInput("정리",n,n==2);
            if(n==2 || n>30) assertThatThrownBy(() -> MeetingInputs.parseFinalize(request)).isInstanceOf(ApiFailure.class);
            else assertThat(MeetingInputs.parseFinalize(request)).isNotNull();
        }
    }

    @Test
    void b24FileBoundaryIsInBytes() {
        int limit=10*1024*1024;
        for(int n:new int[]{0,1,limit-1,limit,limit+1}) {
            var bytes=new byte[n];
            Arrays.fill(bytes,(byte)'x');
            var file=new MockMultipartFile("file","test.txt","text/plain",bytes);
            var scope=AttachmentUpload.Scope.PRIVATE;
            var target=new AttachmentUpload.Target(null,null,null,null);
            var kind=AttachmentUpload.Kind.ATTACHMENT;
            if (n==0 || n>limit)
                assertThatThrownBy(() -> UploadInput.read(file,scope,target,kind)).isInstanceOf(ApiFailure.class);
            else assertThat(UploadInput.read(file,scope,target,kind).bytes().length).isEqualTo(n);
        }
    }
}
