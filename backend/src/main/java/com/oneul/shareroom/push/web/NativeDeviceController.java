package com.oneul.shareroom.push.web;

import java.util.UUID;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.push.application.NativeDevices;

import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import static com.oneul.shareroom.api.ApiRequest.accountId;

@RestController
@RequestMapping("/api/push/native-devices")
class NativeDeviceController {
    private final NativeDevices devices;

    NativeDeviceController(NativeDevices devices) {
        this.devices = devices;
    }

    @PutMapping("/{id}")
    NativeDevices.Device register(@AuthenticationPrincipal AccountOidcUser user, HttpSession session,
            @PathVariable UUID id, @RequestBody NativeDevices.Registration input) {
        return devices.register(accountId(user), session.getId(), id, input);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id) {
        devices.remove(accountId(user), id);
    }
}
