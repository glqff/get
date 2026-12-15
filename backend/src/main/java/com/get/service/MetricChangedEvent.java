package com.get.service;

/**
 * 指标新建 / 修改 / 删除后同步发布。物化加速（MetricMvService）据此判断要不要建、重建或删掉视图；
 * 监听器只把活儿放进自己的队列，不在发布线程里做耗时操作。
 */
public record MetricChangedEvent(String spaceId, Long metricId, boolean deleted) {
}
