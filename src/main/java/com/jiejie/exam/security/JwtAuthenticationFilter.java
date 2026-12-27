package com.jiejie.exam.security;

import com.jiejie.exam.domain.mapper.ExamUserMapper;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * 从 Authorization 头里取 Bearer 令牌，解析成功后放进 SecurityContext。
 *
 * <p>解析失败、账号已停用、或 token_version 不匹配时这里直接写 401 并结束，
 * 不放行到后续过滤器 —— 否则请求会以匿名身份走到 Controller，最后抛出的是 500 而不是 401。
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";

    private final JwtUtil jwtUtil;
    private final ExamUserMapper userMapper;

    @Autowired
    public JwtAuthenticationFilter(JwtUtil jwtUtil, ExamUserMapper userMapper) {
        this.jwtUtil = jwtUtil;
        this.userMapper = userMapper;
    }

    /** 兼容仅验签的轻量单测构造方式。 */
    public JwtAuthenticationFilter(JwtUtil jwtUtil) {
        this(jwtUtil, null);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.startsWith(BEARER)) {
            String token = header.substring(BEARER.length());
            try {
                Principal principal = jwtUtil.parse(token);
                if (userMapper != null) {
                    Integer currentVersion = userMapper.findActiveTokenVersionById(principal.userId());
                    if (currentVersion == null || currentVersion != principal.tokenVersion()) {
                        rejectUnauthorized(response, "登录状态已失效，请重新登录");
                        return;
                    }
                }
                UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                        principal, null, List.of(new SimpleGrantedAuthority("ROLE_" + principal.role())));
                SecurityContextHolder.getContext().setAuthentication(auth);
            } catch (JwtException | IllegalArgumentException e) {
                rejectUnauthorized(response, "登录已失效，请重新登录");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private void rejectUnauthorized(HttpServletResponse response, String message) throws IOException {
        SecurityContextHolder.clearContext();
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":401,\"message\":\"" + message + "\"}");
    }
}
