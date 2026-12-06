package com.wisread.configcenter;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;
import org.postgresql.util.PGobject;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * PostgreSQL JSONB ↔ Java String 映射处理器。
 *
 * <p>项目数据源未配置 {@code stringtype=unspecified}，直接 setString 写 JSONB 会报
 * 「column is of type jsonb but expression is of type character varying」，
 * 故写入时显式包装为 {@link PGobject}（与现有 pgvector 的处理方式一致）；
 * 读取时驱动已将 JSONB 返回为文本，直接 getString。
 *
 * <p>配合 MyBatis-Plus 使用：实体 JSONB 字段标注
 * {@code @TableField(typeHandler = JsonbTypeHandler.class)}，
 * 实体类标注 {@code @TableName(autoResultMap = true)} 以保证查询结果回填。
 */
@MappedTypes(String.class)
public class JsonbTypeHandler extends BaseTypeHandler<String> {

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, String parameter, JdbcType jdbcType)
            throws SQLException {
        PGobject jsonb = new PGobject();
        jsonb.setType("jsonb");
        jsonb.setValue(parameter);
        ps.setObject(i, jsonb);
    }

    @Override
    public String getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return rs.getString(columnName);
    }

    @Override
    public String getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return rs.getString(columnIndex);
    }

    @Override
    public String getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return cs.getString(columnIndex);
    }
}
