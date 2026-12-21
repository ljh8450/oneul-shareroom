package com.oneul.shareroom.api;

import java.util.UUID;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.auth.ApiSecurityErrors;
import com.oneul.shareroom.incident.MeetingFailureQueue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.servlet.HandlerMapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class ApiStorageDiagnosticsTest {
    @Test
    void deploymentAndRequestCanBeCorrelatedWithoutOwnerPathPayloadOrExceptionMessage(CapturedOutput output)
            throws Exception {
        var owner = UUID.randomUUID();
        var user = mock(AccountOidcUser.class);
        when(user.getAccountId()).thenReturn(owner);
        var queue = mock(MeetingFailureQueue.class);
        when(queue.record(any(), eq(owner))).thenReturn(true);
        var advice = new ApiControllerAdvice(mock(ApiSecurityErrors.class), queue, "1234567890abcdef");
        var request = new MockHttpServletRequest("POST", "/api/teams/private-path/meetings");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/teams/{teamId}/meetings");
        request.setUserPrincipal(new TestingAuthenticationToken(user, "private-credentials"));
        request.setContent("private-body".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        request.addHeader("Authorization", "Bearer private-header");
        var response = new MockHttpServletResponse();
        advice.storageFailure(new DataAccessResourceFailureException("private-input"), request, response);
        UUID id = UUID.fromString(response.getHeader("X-Meeting-Failure-Reference"));
        verify(queue).record(id, owner);
        assertThat(output.getAll()).contains("storage_failure requestId=" + id
                + " release=1234567890abcdef route=meeting_write error=database")
                .doesNotContain("private-path", "private-input", "private-credentials", "private-header", "private-body", owner.toString());
    }
}
