package com.jiejie.exam.web;

import com.jiejie.exam.security.AuthService;
import com.jiejie.exam.security.Principal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class AuthController {

    public record LoginRequest(@NotBlank @Size(max = 64) String username,
                               @NotBlank @Size(max = 128) String password) {
    }

    public record LoginResponse(String token, Long userId, String role, String realName) {
    }

    public record CreateUserRequest(@NotBlank @Size(max = 64) String username,
                                    @NotBlank @Size(max = 128) String password,
                                    @NotBlank @Size(max = 64) String realName,
                                    @NotBlank @Size(max = 16) String role) {
    }

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/auth/login")
    public ApiResponse<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        AuthService.LoginResult result = authService.login(request.username(), request.password());
        Principal p = result.principal();
        return ApiResponse.ok(new LoginResponse(result.token(), p.userId(), p.role(), p.realName()));
    }

    /**
     * 建账号。路径在 /api/teacher/ 下，由 Spring Security 的 ROLE_teacher 拦住；
     * 方法内再判一次 me.isTeacher()，是给「路径规则哪天被改宽」留的兜底。
     *
     * <p><b>@Valid 不能省。</b>少了它，CreateUserRequest 上的 @NotBlank
     * 一个都不会执行 —— 实测空口令账号能建出来、还能用空口令登录，
     * 纯空格的用户名也能入库。校验注解不配 @Valid 就是一段死代码。
     */
    @PostMapping("/teacher/users")
    public ApiResponse<Long> createUser(@Valid @RequestBody CreateUserRequest request,
                                        @AuthenticationPrincipal Principal me) {
        if (me == null || !me.isTeacher()) {
            throw new BusinessException(403, "只有老师可以建账号");
        }
        return ApiResponse.ok(authService.createUser(request.username(), request.password(),
                request.realName(), request.role()));
    }
}
