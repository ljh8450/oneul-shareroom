package com.oneul.shareroom.support.web;

import com.oneul.shareroom.support.OperatorScope;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BrowserTimingControllerTest {
    @Test void consentAndBounds() {
        OperatorScope scope = mock(OperatorScope.class);
        var controller = new BrowserTimingController(scope);
        var t = new BrowserTimingController.Timing(BrowserTimingController.Kind.FCP,true,123);
        controller.accept("no","0","0",t);
        controller.accept("yes","1","0",t);
        controller.accept("yes","0","1",t);
        controller.accept("yes","0","0",new BrowserTimingController.Timing(t.kind(),true,60001));
        controller.accept("yes","0","0",t);
        assertThrows(com.oneul.shareroom.api.ApiFailure.class, () -> controller.read(null));
        when(scope.isMaster(null)).thenReturn(true);
        var rows = controller.read(null).getBody();
        assertEquals(1,rows.stream().mapToLong(BrowserTimingController.Row::count).sum());
        assertEquals(130,rows.getFirst().p75());
    }
}
