#!/usr/bin/env bash
# 把 indexes.spec 里的索引加到 Doris：逐表执行，等待每个变更 / 构建任务完成后再继续，可重复执行（已存在的索引会跳过）。
#
# 用法：
#   bash deploy/doris/apply_indexes.sh                       # 默认通过本机容器 doris4 里的 mysql 客户端执行
#   DORIS_MYSQL="mysql -h10.0.0.8 -P9030 -uroot -pxxx" bash deploy/doris/apply_indexes.sh
#   DORIS_DB=ecom_dw bash deploy/doris/apply_indexes.sh
set -uo pipefail
cd "$(dirname "$0")"
if [ -d /Applications/Docker.app/Contents/Resources/bin ]; then export PATH="/Applications/Docker.app/Contents/Resources/bin:$PATH"; fi

DB="${DORIS_DB:-ecom_dw}"
MYSQL="${DORIS_MYSQL:-docker exec -i doris4 mysql -uroot -P9030 -h127.0.0.1}"
# </dev/null：不让 mysql 客户端吃掉 while read 循环的标准输入
q() { $MYSQL -N -e "$1" 2>&1 </dev/null; }

existing() { q "SHOW INDEX FROM ${DB}.$1" | awk -F'\t' '{print $3}'; }

# 等这张表的 schema change 全部结束
wait_alter() {
  local t="$1" i s
  for i in $(seq 1 120); do
    s=$(q "SHOW ALTER TABLE COLUMN FROM ${DB} WHERE TableName = '$t' ORDER BY CreateTime DESC LIMIT 1" | awk -F'\t' '{print $10}')
    case "$s" in ""|FINISHED|CANCELLED) [ "$s" = "CANCELLED" ] && echo "    ! schema change 被取消" ; return 0 ;; esac
    sleep 2
  done
  echo "    ! 等待 schema change 超时"; return 1
}
# 等这张表的 BUILD INDEX 任务全部结束
wait_build() {
  local t="$1" i n
  for i in $(seq 1 300); do
    n=$(q "SHOW BUILD INDEX FROM ${DB} WHERE TableName = '$t'" | awk -F'\t' '$8 != "FINISHED" && $8 != "CANCELLED"' | wc -l | tr -d ' ')
    [ "$n" = "0" ] && return 0
    sleep 2
  done
  echo "    ! 等待 BUILD INDEX 超时（还有 $n 个任务）"; return 1
}

added_inv=0; added_ng=0; skipped=0
while IFS="|" read -r -u 3 t inv ng; do
  [ -z "$t" ] && continue
  echo "== ${DB}.${t}"
  have=" $(existing "$t" | tr '\n' ' ') "

  # 1) NGram BloomFilter（真正的 schema change，逐个等待）
  if [ -n "$ng" ]; then
    IFS=',' read -ra arr <<< "$ng"
    for x in "${arr[@]}"; do
      c="${x%%:*}"; m="${x#*:}"; name="idx_${c}_ngram"
      if [[ "$have" == *" $name "* ]]; then skipped=$((skipped + 1)); continue; fi
      out=$(q "ALTER TABLE ${DB}.${t} ADD INDEX ${name} (\`${c}\`) USING NGRAM_BF PROPERTIES(\"gram_size\" = \"2\", \"bf_size\" = \"1024\") COMMENT '${m}'")
      if [ -n "$out" ]; then echo "    ! ${name}: ${out}"; continue; fi
      wait_alter "$t" && { echo "    + ${name}（NGRAM_BF）"; added_ng=$((added_ng + 1)); }
    done
  fi

  # 2) 倒排索引：一条 ALTER 加完（轻量变更），再逐个 BUILD INDEX 给历史数据建索引
  IFS=',' read -ra arr <<< "$inv"
  clauses=""; names=()
  for x in "${arr[@]}"; do
    c="${x%%:*}"; m="${x#*:}"; name="idx_${c}"
    if [[ "$have" == *" $name "* ]]; then skipped=$((skipped + 1)); continue; fi
    clauses="${clauses}${clauses:+, }ADD INDEX ${name} (\`${c}\`) USING INVERTED COMMENT '${m}'"
    names+=("$name")
  done
  if [ ${#names[@]} -gt 0 ]; then
    out=$(q "ALTER TABLE ${DB}.${t} ${clauses}")
    if [ -n "$out" ]; then echo "    ! 添加倒排索引失败：${out}"; continue; fi
    wait_alter "$t"
    for name in "${names[@]}"; do
      out=$(q "BUILD INDEX ${name} ON ${DB}.${t}")
      [ -n "$out" ] && echo "    ! BUILD INDEX ${name}: ${out}"
    done
    wait_build "$t" && { echo "    + ${names[*]}（INVERTED，历史分区已构建）"; added_inv=$((added_inv + ${#names[@]})); }
  fi
done 3< indexes.spec

echo
echo "完成：新增倒排索引 ${added_inv} 个、NGram 索引 ${added_ng} 个，跳过已存在的 ${skipped} 个。"
echo "校验：SHOW INDEX FROM ${DB}.<表名>;  SHOW BUILD INDEX FROM ${DB};"
