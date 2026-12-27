package com.jiejie.exam.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.jiejie.exam.domain.entity.ExamUser;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ExamUserMapper extends BaseMapper<ExamUser> {

    /** 登录时用。username 上有唯一索引，这条查询走索引且最多返回一行 */
    @Select("SELECT id, username, password_hash, real_name, role, status, token_version, created_at " +
            "FROM exam_user WHERE username = #{username} AND status = 'active'")
    ExamUser findActiveByUsername(@Param("username") String username);

    /** 鉴权回查用：用户被停用或不存在时返回 null，否则返回当前 token_version。 */
    @Select("SELECT token_version FROM exam_user WHERE id = #{id} AND status = 'active'")
    Integer findActiveTokenVersionById(@Param("id") Long id);

    /** 自增令牌世代号，使该用户此前签发的所有 JWT 立即失效。 */
    @Update("UPDATE exam_user SET token_version = token_version + 1 WHERE id = #{id}")
    int bumpTokenVersion(@Param("id") Long id);
}
