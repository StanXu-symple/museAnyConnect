package com.muse.connect.repository;

import com.muse.connect.config.AppProperties;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.model.RelayExecutionRecord;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.function.Predicate;

/**
 * 用于保存最近中转调用记录的 JVM 定长环形缓冲区，避免审计流水写入 SQLite 导致数据库膨胀。
 */
@Component
public class RelayActivityBuffer {

    private final ConcurrentLinkedDeque<RelayExecutionRecord> deque = new ConcurrentLinkedDeque<>();
    private final int maxSize;

    public RelayActivityBuffer(AppProperties properties) {
        this.maxSize = properties.getActivityBufferSize();
    }

    public void record(
            String profileId,
            ConnectorType type,
            String action,
            boolean success,
            int statusCode,
            long durationMs,
            String summary
    ) {
        String safeSummary = summary == null
                ? RouteConstants.EMPTY
                : (summary.length() > 160 ? summary.substring(0, 157) + HttpConstants.ELLIPSIS : summary);
        deque.addFirst(new RelayExecutionRecord(
                System.currentTimeMillis(),
                profileId,
                type,
                action,
                success,
                statusCode,
                durationMs,
                safeSummary
        ));
        while (deque.size() > maxSize) {
            deque.pollLast();
        }
    }

    public List<RelayExecutionRecord> recent(int limit) {
        return recentFiltered(limit, item -> true);
    }

    /** 按调用方可见策略（Profile 绑定与 Scope）过滤返回最近中转活动记录，防止跨 Profile 泄漏 */
    public List<RelayExecutionRecord> recentFiltered(int limit, Predicate<RelayExecutionRecord> filter) {
        List<RelayExecutionRecord> result = new ArrayList<>(Math.min(limit, maxSize));
        int count = 0;
        for (RelayExecutionRecord item : deque) {
            if (filter != null && !filter.test(item)) {
                continue;
            }
            if (count++ >= limit) {
                break;
            }
            result.add(item);
        }
        return result;
    }

    /** 统计满足可见过滤条件的环形缓冲记录数 */
    public int countFiltered(Predicate<RelayExecutionRecord> filter) {
        if (filter == null) {
            return deque.size();
        }
        int count = 0;
        for (RelayExecutionRecord item : deque) {
            if (filter.test(item)) {
                count++;
            }
        }
        return count;
    }

    public int size() {
        return deque.size();
    }

    public int capacity() {
        return maxSize;
    }
}
