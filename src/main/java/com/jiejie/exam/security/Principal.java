package com.jiejie.exam.security;

/** 当前登录用户。JWT 里带这五个字段，过滤器按 userId 回查 status + tokenVersion 支持即时吊销。 */
public record Principal(Long userId, String username, String role, String realName, int tokenVersion) {

    /** 向后兼容旧测试与无版本号调用点，默认 tokenVersion=0。 */
    public Principal(Long userId, String username, String role, String realName) {
        this(userId, username, role, realName, 0);
    }

    public boolean isTeacher() {
        return "teacher".equals(role);
    }
}
