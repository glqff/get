-- GET Chat BI：为 ecom_dw 的问数常用字段补充索引（由 gen_indexes.sh 根据 indexes.spec 生成，请勿手改）
-- 原则：
--   1) 倒排索引（INVERTED，不分词）：枚举型筛选字段（状态 / 类型 / 等级 / 类目 / 品牌），
--      以及跨表分段查询时 IN (...) 绑定用的关联键；
--   2) NGram BloomFilter：名称 / 标题类字段，加速 LIKE '%关键词%'（gram_size=2，适合两个字起的中文关键词）；
--   3) 时间字段 pt 已经是分区键，不需要索引；表里原有的索引保持不动。
-- 说明：
--   ADD INDEX ... USING INVERTED 是轻量变更，只对新写入的数据生效，历史数据要再执行 BUILD INDEX；
--   NGRAM_BF 会触发一次 schema change（重写数据），同一张表同一时间只能有一个，所以要等它 FINISHED 再做下一步。
-- 建议用同目录的 apply_indexes.sh 执行（会等待每个任务完成并校验）；回滚用 indexes_rollback.sql。

-- ---------------------------------------------------------------- dwm_cs_ticket_detail_di
ALTER TABLE ecom_dw.dwm_cs_ticket_detail_di ADD INDEX idx_ticket_title_ngram (`ticket_title`) USING NGRAM_BF PROPERTIES("gram_size" = "2", "bf_size" = "1024") COMMENT '工单标题模糊搜索';
ALTER TABLE ecom_dw.dwm_cs_ticket_detail_di
  ADD INDEX idx_priority_name (`priority_name`) USING INVERTED COMMENT '工单等级',
  ADD INDEX idx_ticket_status_name (`ticket_status_name`) USING INVERTED COMMENT '工单状态',
  ADD INDEX idx_level1_type_name (`level1_type_name`) USING INVERTED COMMENT '工单一级类型',
  ADD INDEX idx_level2_type_name (`level2_type_name`) USING INVERTED COMMENT '工单二级类型',
  ADD INDEX idx_level3_type_name (`level3_type_name`) USING INVERTED COMMENT '工单三级类型',
  ADD INDEX idx_level1_category_name (`level1_category_name`) USING INVERTED COMMENT '一级类目',
  ADD INDEX idx_order_id (`order_id`) USING INVERTED COMMENT '订单号（跨表关联）',
  ADD INDEX idx_buyer_id (`buyer_id`) USING INVERTED COMMENT '买家id（跨表关联）';
BUILD INDEX idx_priority_name ON ecom_dw.dwm_cs_ticket_detail_di;
BUILD INDEX idx_ticket_status_name ON ecom_dw.dwm_cs_ticket_detail_di;
BUILD INDEX idx_level1_type_name ON ecom_dw.dwm_cs_ticket_detail_di;
BUILD INDEX idx_level2_type_name ON ecom_dw.dwm_cs_ticket_detail_di;
BUILD INDEX idx_level3_type_name ON ecom_dw.dwm_cs_ticket_detail_di;
BUILD INDEX idx_level1_category_name ON ecom_dw.dwm_cs_ticket_detail_di;
BUILD INDEX idx_order_id ON ecom_dw.dwm_cs_ticket_detail_di;
BUILD INDEX idx_buyer_id ON ecom_dw.dwm_cs_ticket_detail_di;

-- ---------------------------------------------------------------- dwm_trade_order_detail_di
ALTER TABLE ecom_dw.dwm_trade_order_detail_di ADD INDEX idx_spu_name_ngram (`spu_name`) USING NGRAM_BF PROPERTIES("gram_size" = "2", "bf_size" = "1024") COMMENT '商品名称模糊搜索';
ALTER TABLE ecom_dw.dwm_trade_order_detail_di
  ADD INDEX idx_sub_order_status_name (`sub_order_status_name`) USING INVERTED COMMENT '子订单状态',
  ADD INDEX idx_biz_channel_name (`biz_channel_name`) USING INVERTED COMMENT '业务渠道',
  ADD INDEX idx_level1_category_name (`level1_category_name`) USING INVERTED COMMENT '一级类目',
  ADD INDEX idx_brand_name (`brand_name`) USING INVERTED COMMENT '品牌',
  ADD INDEX idx_buyer_id (`buyer_id`) USING INVERTED COMMENT '买家id（跨表关联）',
  ADD INDEX idx_spu_id (`spu_id`) USING INVERTED COMMENT '商品id（跨表关联）';
BUILD INDEX idx_sub_order_status_name ON ecom_dw.dwm_trade_order_detail_di;
BUILD INDEX idx_biz_channel_name ON ecom_dw.dwm_trade_order_detail_di;
BUILD INDEX idx_level1_category_name ON ecom_dw.dwm_trade_order_detail_di;
BUILD INDEX idx_brand_name ON ecom_dw.dwm_trade_order_detail_di;
BUILD INDEX idx_buyer_id ON ecom_dw.dwm_trade_order_detail_di;
BUILD INDEX idx_spu_id ON ecom_dw.dwm_trade_order_detail_di;

-- ---------------------------------------------------------------- dwm_trade_refund_detail_di
ALTER TABLE ecom_dw.dwm_trade_refund_detail_di ADD INDEX idx_spu_name_ngram (`spu_name`) USING NGRAM_BF PROPERTIES("gram_size" = "2", "bf_size" = "1024") COMMENT '商品名称模糊搜索';
ALTER TABLE ecom_dw.dwm_trade_refund_detail_di
  ADD INDEX idx_order_id (`order_id`) USING INVERTED COMMENT '订单号（跨表关联）',
  ADD INDEX idx_sub_order_id (`sub_order_id`) USING INVERTED COMMENT '子订单号（跨表关联）',
  ADD INDEX idx_buyer_id (`buyer_id`) USING INVERTED COMMENT '买家id（跨表关联）',
  ADD INDEX idx_refund_status_name (`refund_status_name`) USING INVERTED COMMENT '退款状态',
  ADD INDEX idx_refund_type_name (`refund_type_name`) USING INVERTED COMMENT '退款类型',
  ADD INDEX idx_refund_reason (`refund_reason`) USING INVERTED COMMENT '退款原因',
  ADD INDEX idx_level1_category_name (`level1_category_name`) USING INVERTED COMMENT '一级类目',
  ADD INDEX idx_responsible_party_name (`responsible_party_name`) USING INVERTED COMMENT '责任方';
BUILD INDEX idx_order_id ON ecom_dw.dwm_trade_refund_detail_di;
BUILD INDEX idx_sub_order_id ON ecom_dw.dwm_trade_refund_detail_di;
BUILD INDEX idx_buyer_id ON ecom_dw.dwm_trade_refund_detail_di;
BUILD INDEX idx_refund_status_name ON ecom_dw.dwm_trade_refund_detail_di;
BUILD INDEX idx_refund_type_name ON ecom_dw.dwm_trade_refund_detail_di;
BUILD INDEX idx_refund_reason ON ecom_dw.dwm_trade_refund_detail_di;
BUILD INDEX idx_level1_category_name ON ecom_dw.dwm_trade_refund_detail_di;
BUILD INDEX idx_responsible_party_name ON ecom_dw.dwm_trade_refund_detail_di;

-- ---------------------------------------------------------------- dwm_cs_repay_detail_df
ALTER TABLE ecom_dw.dwm_cs_repay_detail_df
  ADD INDEX idx_order_id (`order_id`) USING INVERTED COMMENT '订单号（跨表关联）',
  ADD INDEX idx_ticket_id (`ticket_id`) USING INVERTED COMMENT '工单号（跨表关联）',
  ADD INDEX idx_repay_status_name (`repay_status_name`) USING INVERTED COMMENT '赔付状态',
  ADD INDEX idx_pay_status_name (`pay_status_name`) USING INVERTED COMMENT '打款状态',
  ADD INDEX idx_level1_reason_name (`level1_reason_name`) USING INVERTED COMMENT '一级赔付原因';
BUILD INDEX idx_order_id ON ecom_dw.dwm_cs_repay_detail_df;
BUILD INDEX idx_ticket_id ON ecom_dw.dwm_cs_repay_detail_df;
BUILD INDEX idx_repay_status_name ON ecom_dw.dwm_cs_repay_detail_df;
BUILD INDEX idx_pay_status_name ON ecom_dw.dwm_cs_repay_detail_df;
BUILD INDEX idx_level1_reason_name ON ecom_dw.dwm_cs_repay_detail_df;

-- ---------------------------------------------------------------- dwm_coupon_detail_di
ALTER TABLE ecom_dw.dwm_coupon_detail_di ADD INDEX idx_template_title_ngram (`template_title`) USING NGRAM_BF PROPERTIES("gram_size" = "2", "bf_size" = "1024") COMMENT '券模板标题模糊搜索';
ALTER TABLE ecom_dw.dwm_coupon_detail_di
  ADD INDEX idx_user_id (`user_id`) USING INVERTED COMMENT '用户id（跨表关联）',
  ADD INDEX idx_template_id (`template_id`) USING INVERTED COMMENT '券模板id',
  ADD INDEX idx_activity_id (`activity_id`) USING INVERTED COMMENT '活动id',
  ADD INDEX idx_discount_way_name (`discount_way_name`) USING INVERTED COMMENT '优惠方式',
  ADD INDEX idx_found_type_name (`found_type_name`) USING INVERTED COMMENT '出资方类型';
BUILD INDEX idx_user_id ON ecom_dw.dwm_coupon_detail_di;
BUILD INDEX idx_template_id ON ecom_dw.dwm_coupon_detail_di;
BUILD INDEX idx_activity_id ON ecom_dw.dwm_coupon_detail_di;
BUILD INDEX idx_discount_way_name ON ecom_dw.dwm_coupon_detail_di;
BUILD INDEX idx_found_type_name ON ecom_dw.dwm_coupon_detail_di;

-- ---------------------------------------------------------------- dwm_goods_detail_df
ALTER TABLE ecom_dw.dwm_goods_detail_df ADD INDEX idx_spu_name_ngram (`spu_name`) USING NGRAM_BF PROPERTIES("gram_size" = "2", "bf_size" = "1024") COMMENT '商品名称模糊搜索';
ALTER TABLE ecom_dw.dwm_goods_detail_df
  ADD INDEX idx_spu_status_name (`spu_status_name`) USING INVERTED COMMENT '商品状态',
  ADD INDEX idx_level1_category_name (`level1_category_name`) USING INVERTED COMMENT '一级类目',
  ADD INDEX idx_brand_name (`brand_name`) USING INVERTED COMMENT '品牌',
  ADD INDEX idx_source_type_name (`source_type_name`) USING INVERTED COMMENT '商品来源';
BUILD INDEX idx_spu_status_name ON ecom_dw.dwm_goods_detail_df;
BUILD INDEX idx_level1_category_name ON ecom_dw.dwm_goods_detail_df;
BUILD INDEX idx_brand_name ON ecom_dw.dwm_goods_detail_df;
BUILD INDEX idx_source_type_name ON ecom_dw.dwm_goods_detail_df;

-- ---------------------------------------------------------------- dwm_scm_detail_di
ALTER TABLE ecom_dw.dwm_scm_detail_di
  ADD INDEX idx_seller_id (`seller_id`) USING INVERTED COMMENT '卖家id（跨表关联）',
  ADD INDEX idx_merchant_id (`merchant_id`) USING INVERTED COMMENT '商家id（跨表关联）',
  ADD INDEX idx_spu_id (`spu_id`) USING INVERTED COMMENT '商品id（跨表关联）',
  ADD INDEX idx_inbound_status_name (`inbound_status_name`) USING INVERTED COMMENT '入库状态',
  ADD INDEX idx_check_status_name (`check_status_name`) USING INVERTED COMMENT '质检状态',
  ADD INDEX idx_sorting_status_name (`sorting_status_name`) USING INVERTED COMMENT '分拣状态',
  ADD INDEX idx_level1_category_name (`level1_category_name`) USING INVERTED COMMENT '一级类目',
  ADD INDEX idx_brand_name (`brand_name`) USING INVERTED COMMENT '品牌';
BUILD INDEX idx_seller_id ON ecom_dw.dwm_scm_detail_di;
BUILD INDEX idx_merchant_id ON ecom_dw.dwm_scm_detail_di;
BUILD INDEX idx_spu_id ON ecom_dw.dwm_scm_detail_di;
BUILD INDEX idx_inbound_status_name ON ecom_dw.dwm_scm_detail_di;
BUILD INDEX idx_check_status_name ON ecom_dw.dwm_scm_detail_di;
BUILD INDEX idx_sorting_status_name ON ecom_dw.dwm_scm_detail_di;
BUILD INDEX idx_level1_category_name ON ecom_dw.dwm_scm_detail_di;
BUILD INDEX idx_brand_name ON ecom_dw.dwm_scm_detail_di;

-- ---------------------------------------------------------------- dim_merchant_df
ALTER TABLE ecom_dw.dim_merchant_df ADD INDEX idx_company_name_ngram (`company_name`) USING NGRAM_BF PROPERTIES("gram_size" = "2", "bf_size" = "1024") COMMENT '公司名称模糊搜索';
ALTER TABLE ecom_dw.dim_merchant_df
  ADD INDEX idx_user_id (`user_id`) USING INVERTED COMMENT '用户id（跨表关联）',
  ADD INDEX idx_merchant_type_name (`merchant_type_name`) USING INVERTED COMMENT '商家类型',
  ADD INDEX idx_merchant_apply_status_name (`merchant_apply_status_name`) USING INVERTED COMMENT '入驻状态',
  ADD INDEX idx_brand_type_name (`brand_type_name`) USING INVERTED COMMENT '品牌类型',
  ADD INDEX idx_company_province (`company_province`) USING INVERTED COMMENT '公司所在省';
BUILD INDEX idx_user_id ON ecom_dw.dim_merchant_df;
BUILD INDEX idx_merchant_type_name ON ecom_dw.dim_merchant_df;
BUILD INDEX idx_merchant_apply_status_name ON ecom_dw.dim_merchant_df;
BUILD INDEX idx_brand_type_name ON ecom_dw.dim_merchant_df;
BUILD INDEX idx_company_province ON ecom_dw.dim_merchant_df;

-- ---------------------------------------------------------------- ads_merchant_profile
ALTER TABLE ecom_dw.ads_merchant_profile
  ADD INDEX idx_merchant_id (`merchant_id`) USING INVERTED COMMENT '商家id（跨表关联）',
  ADD INDEX idx_user_id (`user_id`) USING INVERTED COMMENT '用户id（跨表关联）',
  ADD INDEX idx_merchant_type_name (`merchant_type_name`) USING INVERTED COMMENT '商家类型',
  ADD INDEX idx_brand_type_name (`brand_type_name`) USING INVERTED COMMENT '品牌类型';
BUILD INDEX idx_merchant_id ON ecom_dw.ads_merchant_profile;
BUILD INDEX idx_user_id ON ecom_dw.ads_merchant_profile;
BUILD INDEX idx_merchant_type_name ON ecom_dw.ads_merchant_profile;
BUILD INDEX idx_brand_type_name ON ecom_dw.ads_merchant_profile;

-- ---------------------------------------------------------------- dwd_merchant_appeal_detail_df
ALTER TABLE ecom_dw.dwd_merchant_appeal_detail_df
  ADD INDEX idx_spu_id (`spu_id`) USING INVERTED COMMENT '商品id（跨表关联）',
  ADD INDEX idx_appeal_status_name (`appeal_status_name`) USING INVERTED COMMENT '申诉状态',
  ADD INDEX idx_apply_type_name (`apply_type_name`) USING INVERTED COMMENT '申诉类型',
  ADD INDEX idx_level1_category_name (`level1_category_name`) USING INVERTED COMMENT '一级类目';
BUILD INDEX idx_spu_id ON ecom_dw.dwd_merchant_appeal_detail_df;
BUILD INDEX idx_appeal_status_name ON ecom_dw.dwd_merchant_appeal_detail_df;
BUILD INDEX idx_apply_type_name ON ecom_dw.dwd_merchant_appeal_detail_df;
BUILD INDEX idx_level1_category_name ON ecom_dw.dwd_merchant_appeal_detail_df;

-- ---------------------------------------------------------------- dwd_merchant_deposit_recharge_df
ALTER TABLE ecom_dw.dwd_merchant_deposit_recharge_df
  ADD INDEX idx_user_id (`user_id`) USING INVERTED COMMENT '用户id（跨表关联）';
BUILD INDEX idx_user_id ON ecom_dw.dwd_merchant_deposit_recharge_df;

