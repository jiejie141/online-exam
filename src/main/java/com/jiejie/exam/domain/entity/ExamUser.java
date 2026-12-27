package com.jiejie.exam.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("exam_user")
public class ExamUser {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String username;
    /** BCrypt 哈希，明文不落库 */
    private String passwordHash;
    private String realName;
    /** student | teacher */
    private String role;
    private String status;
    /** 令牌世代号：停用/改密/吊销时自增，使已签发旧 JWT 立即失效 */
    private Integer tokenVersion;
    private LocalDateTime createdAt;
}
