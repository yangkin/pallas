package com.tcl.csot.zhiye.controller;

import com.tcl.csot.zhiye.config.AuthProperties;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.service.admin.AdminService;
import com.tcl.csot.zhiye.service.common.RateLimitService;
import com.tcl.csot.zhiye.util.CurrentPrincipal;
import com.tcl.csot.zhiye.util.ServerPort;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmployeeSearchControllerTest {

    @Test
    void memberSearchEnforcesWorkspaceRateLimitAndSkipsBlankQueries() {
        AdminService admin = mock(AdminService.class);
        CurrentPrincipal principal = mock(CurrentPrincipal.class);
        AuthProperties auth = mock(AuthProperties.class);
        ServerPort serverPort = mock(ServerPort.class);
        RateLimitService rateLimit = mock(RateLimitService.class);
        HttpServletRequest req = mock(HttpServletRequest.class);

        when(principal.workspaceId()).thenReturn("ws_demo");
        EmployeeSearchController ctrl = new EmployeeSearchController(admin, principal, auth, serverPort);
        ReflectionTestUtils.setField(ctrl, "rateLimit", rateLimit);

        // Blank query returns empty without consuming rate limit quota
        assertThat(ctrl.searchForMemberPicker("   ", req)).isEqualTo(List.of());
        verify(rateLimit, never()).check(anyString(), anyInt(), anyInt(), anyString(), anyString());

        // Non-blank query enforces per-workspace 40/min limit
        doThrow(new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "员工搜索过于频繁，请稍后再试"))
                .when(rateLimit).check(eq("emp-search:ws_demo"), eq(40), eq(60), eq("RATE_LIMITED"), anyString());

        assertThatThrownBy(() -> ctrl.searchForMemberPicker("张", req))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("员工搜索过于频繁");
    }
}
