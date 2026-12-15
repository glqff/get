-- 回滚 indexes.sql 新增的索引（不影响表里原有的索引）
ALTER TABLE ecom_dw.dwm_cs_ticket_detail_di DROP INDEX idx_priority_name, DROP INDEX idx_ticket_status_name, DROP INDEX idx_level1_type_name, DROP INDEX idx_level2_type_name, DROP INDEX idx_level3_type_name, DROP INDEX idx_level1_category_name, DROP INDEX idx_order_id, DROP INDEX idx_buyer_id;
ALTER TABLE ecom_dw.dwm_cs_ticket_detail_di DROP INDEX idx_ticket_title_ngram;
ALTER TABLE ecom_dw.dwm_trade_order_detail_di DROP INDEX idx_sub_order_status_name, DROP INDEX idx_biz_channel_name, DROP INDEX idx_level1_category_name, DROP INDEX idx_brand_name, DROP INDEX idx_buyer_id, DROP INDEX idx_spu_id;
ALTER TABLE ecom_dw.dwm_trade_order_detail_di DROP INDEX idx_spu_name_ngram;
ALTER TABLE ecom_dw.dwm_trade_refund_detail_di DROP INDEX idx_order_id, DROP INDEX idx_sub_order_id, DROP INDEX idx_buyer_id, DROP INDEX idx_refund_status_name, DROP INDEX idx_refund_type_name, DROP INDEX idx_refund_reason, DROP INDEX idx_level1_category_name, DROP INDEX idx_responsible_party_name;
ALTER TABLE ecom_dw.dwm_trade_refund_detail_di DROP INDEX idx_spu_name_ngram;
ALTER TABLE ecom_dw.dwm_cs_repay_detail_df DROP INDEX idx_order_id, DROP INDEX idx_ticket_id, DROP INDEX idx_repay_status_name, DROP INDEX idx_pay_status_name, DROP INDEX idx_level1_reason_name;
ALTER TABLE ecom_dw.dwm_coupon_detail_di DROP INDEX idx_user_id, DROP INDEX idx_template_id, DROP INDEX idx_activity_id, DROP INDEX idx_discount_way_name, DROP INDEX idx_found_type_name;
ALTER TABLE ecom_dw.dwm_coupon_detail_di DROP INDEX idx_template_title_ngram;
ALTER TABLE ecom_dw.dwm_goods_detail_df DROP INDEX idx_spu_status_name, DROP INDEX idx_level1_category_name, DROP INDEX idx_brand_name, DROP INDEX idx_source_type_name;
ALTER TABLE ecom_dw.dwm_goods_detail_df DROP INDEX idx_spu_name_ngram;
ALTER TABLE ecom_dw.dwm_scm_detail_di DROP INDEX idx_seller_id, DROP INDEX idx_merchant_id, DROP INDEX idx_spu_id, DROP INDEX idx_inbound_status_name, DROP INDEX idx_check_status_name, DROP INDEX idx_sorting_status_name, DROP INDEX idx_level1_category_name, DROP INDEX idx_brand_name;
ALTER TABLE ecom_dw.dim_merchant_df DROP INDEX idx_user_id, DROP INDEX idx_merchant_type_name, DROP INDEX idx_merchant_apply_status_name, DROP INDEX idx_brand_type_name, DROP INDEX idx_company_province;
ALTER TABLE ecom_dw.dim_merchant_df DROP INDEX idx_company_name_ngram;
ALTER TABLE ecom_dw.ads_merchant_profile DROP INDEX idx_merchant_id, DROP INDEX idx_user_id, DROP INDEX idx_merchant_type_name, DROP INDEX idx_brand_type_name;
ALTER TABLE ecom_dw.dwd_merchant_appeal_detail_df DROP INDEX idx_spu_id, DROP INDEX idx_appeal_status_name, DROP INDEX idx_apply_type_name, DROP INDEX idx_level1_category_name;
ALTER TABLE ecom_dw.dwd_merchant_deposit_recharge_df DROP INDEX idx_user_id;
