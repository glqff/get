package com.get.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.get.entity.MetricOpsEntities.MetricAutoConfig;
import com.get.entity.MetricOpsEntities.MetricCandidate;
import com.get.entity.MetricOpsEntities.MetricCleanupConfig;
import com.get.entity.MetricOpsEntities.MetricCleanupDomain;
import com.get.entity.MetricOpsEntities.MetricCleanupLog;
import com.get.entity.MetricOpsEntities.MetricRecycle;
import com.get.entity.MetricOpsEntities.MetricMv;
import com.get.entity.MetricOpsEntities.MetricMvConfig;
import com.get.entity.MetricOpsEntities.MetricParseRun;
import com.get.entity.MetricOpsEntities.MetricTask;
import com.get.entity.MetricOpsEntities.MetricTaskRun;
import org.apache.ibatis.annotations.Mapper;

public final class MetricOpsMappers {
    private MetricOpsMappers() {}

    @Mapper public interface MetricAutoConfigMapper extends BaseMapper<MetricAutoConfig> {}
    @Mapper public interface MetricParseRunMapper extends BaseMapper<MetricParseRun> {}
    @Mapper public interface MetricCandidateMapper extends BaseMapper<MetricCandidate> {}
    @Mapper public interface MetricTaskMapper extends BaseMapper<MetricTask> {}
    @Mapper public interface MetricTaskRunMapper extends BaseMapper<MetricTaskRun> {}
    @Mapper public interface MetricMvConfigMapper extends BaseMapper<MetricMvConfig> {}
    @Mapper public interface MetricMvMapper extends BaseMapper<MetricMv> {}
    @Mapper public interface MetricCleanupConfigMapper extends BaseMapper<MetricCleanupConfig> {}
    @Mapper public interface MetricCleanupDomainMapper extends BaseMapper<MetricCleanupDomain> {}
    @Mapper public interface MetricRecycleMapper extends BaseMapper<MetricRecycle> {}
    @Mapper public interface MetricCleanupLogMapper extends BaseMapper<MetricCleanupLog> {}
}
