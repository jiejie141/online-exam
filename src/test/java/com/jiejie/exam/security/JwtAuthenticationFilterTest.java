package com.jiejie.exam.security;

import com.jiejie.exam.domain.mapper.ExamUserMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JwtAuthenticationFilterTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    @Mock
    private ExamUserMapper userMapper;

    @Mock
    private FilterChain chain;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void tokenVersion匹配且账号启用时放行() throws Exception {
        JwtUtil jwt = new JwtUtil(SECRET, 120);
        String token = jwt.create(new Principal(7L, "s001", "student", "学生甲", 2));
        when(userMapper.findActiveTokenVersionById(7L)).thenReturn(2);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        new JwtAuthenticationFilter(jwt, userMapper).doFilterInternal(req, resp, chain);

        verify(chain).doFilter(req, resp);
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void tokenVersion自增后旧令牌立刻401() throws Exception {
        JwtUtil jwt = new JwtUtil(SECRET, 120);
        String oldToken = jwt.create(new Principal(7L, "s001", "student", "学生甲", 2));
        when(userMapper.findActiveTokenVersionById(7L)).thenReturn(3);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + oldToken);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        new JwtAuthenticationFilter(jwt, userMapper).doFilterInternal(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(chain, never()).doFilter(req, resp);
    }

    @Test
    void 账号停用时旧令牌立刻401() throws Exception {
        JwtUtil jwt = new JwtUtil(SECRET, 120);
        String token = jwt.create(new Principal(7L, "s001", "student", "学生甲", 0));
        when(userMapper.findActiveTokenVersionById(7L)).thenReturn(null);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        new JwtAuthenticationFilter(jwt, userMapper).doFilterInternal(req, resp, chain);

        assertEquals(401, resp.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(chain, never()).doFilter(req, resp);
    }
}
