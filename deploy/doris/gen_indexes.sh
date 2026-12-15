#!/usr/bin/env bash
# 由 indexes.spec 生成 indexes.sql 与 indexes_rollback.sql。
# spec 每行：表名|倒排索引列（列:注释，逗号分隔）|NGram 列（列:注释，逗号分隔，可空）
# 用法：bash deploy/doris/gen_indexes.sh [库名，默认 ecom_dw]
set -euo pipefail
cd "$(dirname "$0")"
DB="${1:-ecom_dw}"

{
  cat <<EOF
-- GET Chat BI：为 ${DB} 的问数常用字段补充索引（由 gen_indexes.sh 根据 indexes.spec 生成，请勿手改）
-- 原则：
--   1) 倒排索引（INVERTED，不分词）：枚举型筛选字段（状态 / 类型 / 等级 / 类目 / 品牌），
--      以及跨表分段查询时 IN (...) 绑定用的关联键；
--   2) NGram BloomFilter：名称 / 标题类字段，加速 LIKE '%关键词%'（gram_size=2，适合两个字起的中文关键词）；
--   3) 时间字段 pt 已经是分区键，不需要索引；表里原有的索引保持不动。
-- 说明：
--   ADD INDEX ... USING INVERTED 是轻量变更，只对新写入的数据生效，历史数据要再执行 BUILD INDEX；
--   NGRAM_BF 会触发一次 schema change（重写数据），同一张表同一时间只能有一个，所以要等它 FINISHED 再做下一步。
-- 建议用同目录的 apply_indexes.sh 执行（会等待每个任务完成并校验）；回滚用 indexes_rollback.sql。

EOF
  while IFS='|' read -r t inv ng; do
    [ -z "$t" ] && continue
    echo "-- ---------------------------------------------------------------- $t"
    if [ -n "$ng" ]; then
      IFS=',' read -ra arr <<< "$ng"
      for x in "${arr[@]}"; do
        c="${x%%:*}"; m="${x#*:}"
        echo "ALTER TABLE ${DB}.${t} ADD INDEX idx_${c}_ngram (\`${c}\`) USING NGRAM_BF PROPERTIES(\"gram_size\" = \"2\", \"bf_size\" = \"1024\") COMMENT '${m}';"
      done
    fi
    IFS=',' read -ra arr <<< "$inv"
    line="ALTER TABLE ${DB}.${t}"; sep=""
    for x in "${arr[@]}"; do
      c="${x%%:*}"; m="${x#*:}"
      line="${line}${sep}"$'\n'"  ADD INDEX idx_${c} (\`${c}\`) USING INVERTED COMMENT '${m}'"
      sep=","
    done
    echo "${line};"
    for x in "${arr[@]}"; do c="${x%%:*}"; echo "BUILD INDEX idx_${c} ON ${DB}.${t};"; done
    echo
  done < indexes.spec
} > indexes.sql

{
  echo "-- 回滚 indexes.sql 新增的索引（不影响表里原有的索引）"
  while IFS='|' read -r t inv ng; do
    [ -z "$t" ] && continue
    IFS=',' read -ra arr <<< "$inv"
    line="ALTER TABLE ${DB}.${t}"; sep=""
    for x in "${arr[@]}"; do c="${x%%:*}"; line="${line}${sep} DROP INDEX idx_${c}"; sep=","; done
    echo "${line};"
    if [ -n "$ng" ]; then
      IFS=',' read -ra arr <<< "$ng"
      for x in "${arr[@]}"; do c="${x%%:*}"; echo "ALTER TABLE ${DB}.${t} DROP INDEX idx_${c}_ngram;"; done
    fi
  done < indexes.spec
} > indexes_rollback.sql

echo "已生成 indexes.sql：倒排 $(grep -c 'USING INVERTED' indexes.sql) 个，NGram $(grep -c 'USING NGRAM_BF' indexes.sql) 个；回滚脚本 indexes_rollback.sql"
