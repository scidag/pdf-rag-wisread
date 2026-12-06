package com.wisread.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wisread.entity.ModelRegistry;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Optional;

/**
 * 模型注册表（ModelRegistry）的数据访问接口。
 * 基于 MyBatis-Plus，继承自 {@link BaseRepository}。
 * 注意：model_registry 在租户拦截器白名单内（平台级数据），只读，无租户过滤需求。
 */
@Mapper
public interface ModelRegistryRepository extends BaseRepository<ModelRegistry> {

    /**
     * 按模型类型 + 模型名称精确查询单条注册记录（成本核算、维度校验用）。
     *
     * @param modelType 模型类型（CHAT / EMBEDDING）
     * @param modelName 模型名称
     * @return 注册记录 Optional；未登记则为空
     */
    default Optional<ModelRegistry> findByModelTypeAndModelName(String modelType, String modelName) {
        return Optional.ofNullable(selectOne(new LambdaQueryWrapper<ModelRegistry>()
                .eq(ModelRegistry::getModelType, modelType)
                .eq(ModelRegistry::getModelName, modelName)));
    }

    /**
     * 查询某类型下全部启用（白名单内）的模型。
     *
     * @param modelType 模型类型（CHAT / EMBEDDING）
     * @return 启用中的模型列表
     */
    default List<ModelRegistry> findByModelTypeAndEnabledTrue(String modelType) {
        return selectList(new LambdaQueryWrapper<ModelRegistry>()
                .eq(ModelRegistry::getModelType, modelType)
                .eq(ModelRegistry::getEnabled, true));
    }
}
