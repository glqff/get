package com.get.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.get.entity.Agent;
import com.get.entity.AgentRun;
import com.get.entity.BiEntities.Favorite;
import com.get.entity.BiEntities.HarnessRule;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.BiEntities.Report;
import com.get.entity.BiEntities.ReportFolder;
import com.get.entity.ChatSession;
import com.get.entity.ChatTurn;
import com.get.entity.EvalEntities.AnnotationSample;
import com.get.entity.EvalEntities.EvalAnnotation;
import com.get.entity.EvalEntities.EvalCase;
import com.get.entity.EvalEntities.EvalResult;
import com.get.entity.EvalEntities.EvalRun;
import com.get.entity.EvalEntities.EvalTask;
import com.get.entity.EvalEntities.RsiIteration;
import com.get.entity.EvalEntities.RsiRun;
import com.get.entity.EvalEntities.RsiSchedule;
import com.get.entity.ModelEntities.ModelDef;
import com.get.entity.ModelEntities.ModelProvider;
import com.get.entity.OpsEntities.FileInfo;
import com.get.entity.OpsEntities.MemoryDoc;
import com.get.entity.OpsEntities.MemoryFolder;
import com.get.entity.OpsEntities.MemoryRevision;
import com.get.entity.OpsEntities.MemoryStore;
import com.get.entity.OpsEntities.MessageChannel;
import com.get.entity.PluginEntities.Skill;
import com.get.entity.PluginEntities.SkillVersion;
import com.get.entity.PluginEntities.TableMeta;
import com.get.entity.PluginEntities.ToolItem;
import com.get.entity.PluginEntities.JdbcDriver;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.entity.SessionEvent;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/** 业务表 Mapper 集合（CRUD 走 MyBatis-Plus BaseMapper），每个实体一个，如 Mappers.MetricDefMapper */
public final class Mappers {
    private Mappers() {}

    @Mapper public interface AgentMapper extends BaseMapper<Agent> {}
    @Mapper public interface ChatSessionMapper extends BaseMapper<ChatSession> {}
    @Mapper public interface ChatTurnMapper extends BaseMapper<ChatTurn> {}
    @Mapper public interface SessionEventMapper extends BaseMapper<SessionEvent> {}
    @Mapper public interface AgentRunMapper extends BaseMapper<AgentRun> {}
    @Mapper public interface ModelProviderMapper extends BaseMapper<ModelProvider> {}
    @Mapper public interface ModelDefMapper extends BaseMapper<ModelDef> {}

    @Mapper public interface SkillMapper extends BaseMapper<Skill> {}
    @Mapper public interface SkillVersionMapper extends BaseMapper<SkillVersion> {}
    @Mapper public interface ToolPluginMapper extends BaseMapper<ToolPlugin> {}
    @Mapper public interface JdbcDriverMapper extends BaseMapper<JdbcDriver> {}
    @Mapper public interface ToolItemMapper extends BaseMapper<ToolItem> {}
    @Mapper public interface TableMetaMapper extends BaseMapper<TableMeta> {}

    @Mapper public interface MetricDefMapper extends BaseMapper<MetricDef> {}
    @Mapper public interface HarnessRuleMapper extends BaseMapper<HarnessRule> {}
    @Mapper public interface FavoriteMapper extends BaseMapper<Favorite> {}
    @Mapper public interface ReportMapper extends BaseMapper<Report> {
        /**
         * 记一次打开（看报表页、对外 AI 读取、推送）：同一个人 30 分钟内重复打开只算一次。
         * view_count 放在最前面算（MySQL 按顺序赋值，后面的赋值会看到前面改过的值）；不动 updated_at（列表按更新时间排序）。
         */
        @Update("UPDATE report SET view_count = view_count + IF(last_viewed_by <=> #{userId} AND last_viewed_at > NOW(3) - INTERVAL 30 MINUTE, 0, 1), "
                + "last_viewed_at = NOW(3), last_viewed_by = #{userId}, updated_at = updated_at WHERE id = #{id}")
        int touchView(@Param("id") Long id, @Param("userId") Long userId);
    }
    @Mapper public interface ReportFolderMapper extends BaseMapper<ReportFolder> {}

    @Mapper public interface MessageChannelMapper extends BaseMapper<MessageChannel> {}
    @Mapper public interface FileInfoMapper extends BaseMapper<FileInfo> {}
    @Mapper public interface MemoryStoreMapper extends BaseMapper<MemoryStore> {}
    @Mapper public interface MemoryDocMapper extends BaseMapper<MemoryDoc> {}
    @Mapper public interface MemoryFolderMapper extends BaseMapper<MemoryFolder> {}
    @Mapper public interface MemoryRevisionMapper extends BaseMapper<MemoryRevision> {}

    @Mapper public interface EvalCaseMapper extends BaseMapper<EvalCase> {}
    @Mapper public interface EvalTaskMapper extends BaseMapper<EvalTask> {}
    @Mapper public interface EvalRunMapper extends BaseMapper<EvalRun> {}
    @Mapper public interface EvalResultMapper extends BaseMapper<EvalResult> {}
    @Mapper public interface EvalAnnotationMapper extends BaseMapper<EvalAnnotation> {}
    @Mapper public interface AnnotationSampleMapper extends BaseMapper<AnnotationSample> {}
    @Mapper public interface RsiRunMapper extends BaseMapper<RsiRun> {}
    @Mapper public interface RsiIterationMapper extends BaseMapper<RsiIteration> {}
    @Mapper public interface RsiScheduleMapper extends BaseMapper<RsiSchedule> {}
}
