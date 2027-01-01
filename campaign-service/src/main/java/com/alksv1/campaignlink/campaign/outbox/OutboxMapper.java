package com.alksv1.campaignlink.campaign.outbox;

import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import org.apache.ibatis.annotations.*;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface OutboxMapper {
    record Event(long id, String eventId, String payload, int retryCount, int maxRetries) {}

    @Insert("""
            INSERT INTO outbox_event(event_id, aggregate_id, event_type, payload, sync_version, next_retry_at)
            VALUES (#{message.eventId}, #{message.bizId}, 'BIZ_POLICY_SYNC', #{payload}, #{message.syncVersion}, #{now})
            """)
    void insert(BizPolicySyncMessage message, String payload, LocalDateTime now);

    @Select("""
            <script>
            SELECT id, event_id, payload, retry_count, max_retries FROM outbox_event
            WHERE status = 'PENDING' AND next_retry_at &lt;= #{now}
            <if test="eventId != null">AND event_id = #{eventId}</if>
            ORDER BY id ASC LIMIT #{batchSize} FOR UPDATE SKIP LOCKED
            </script>
            """)
    List<Event> lockDue(String eventId, LocalDateTime now, int batchSize);

    @Update("UPDATE outbox_event SET status = 'PUBLISHED', last_error = NULL WHERE id = #{id}")
    void published(long id);

    @Update("""
            UPDATE outbox_event SET retry_count = retry_count + 1, status = #{status},
                next_retry_at = #{next}, last_error = #{error}
            WHERE id = #{id}
            """)
    void failed(long id, String status, LocalDateTime next, String error);

    @Select("SELECT COUNT(*) FROM outbox_event WHERE status = #{status}")
    long count(String status);
}
