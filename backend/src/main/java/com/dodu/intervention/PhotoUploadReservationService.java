package com.dodu.intervention;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 트랜잭션 밖 사진 업로드의 앞뒤를 짧은 트랜잭션으로 마무리한다.
 *
 * <p>제출은 attempt를 Evaluating(업로드 중)으로 먼저 예약하고 커밋한 뒤 업로드한다. 마감 처리는 Evaluating이 있는 약속을
 * 닫지 않으므로, 마감 전에 접수한 사진은 업로드가 마감을 넘겨도 유효하다(D04).
 *
 * <p>잠금 순서는 참가자 → attempt → 약속이다. 판정 저장(attempt → 약속)과 마감 처리·철회(참가자 → 약속)의 순서와 맞춘다.
 */
@Service
public class PhotoUploadReservationService {
    private static final Logger log = LoggerFactory.getLogger(PhotoUploadReservationService.class);
    /** 저장소 요청 제한(20초)과 확정 시 DB 연결 대기(최대 30초)보다 길게 잡는다. */
    static final Duration UPLOAD_LEASE = Duration.ofSeconds(90);
    /** 응답을 못 받은 업로드가 늦게 저장될 수 있어 바로 지우지 않고 잠시 기다린다. */
    static final Duration ABANDONED_PHOTO_GRACE = Duration.ofMinutes(5);
    static final String UPLOAD_FAILED = "PHOTO_UPLOAD_FAILED";

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final ApplicationEventPublisher events;
    private final PhotoObjectWriter writer;

    public PhotoUploadReservationService(JdbcTemplate jdbc, Clock clock, PlatformTransactionManager transactionManager,
                                         ApplicationEventPublisher events, ObjectProvider<PhotoObjectWriter> writers) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactionManager);
        this.events = events;
        this.writer = writers.getIfAvailable();
    }

    /**
     * 업로드가 끝난 예약을 확정하고 판정 작업을 만든다. 업로드하는 사이 철회·종료됐거나 예약이 정리됐으면
     * 아무것도 바꾸지 않고 false를 돌려준다.
     */
    public boolean confirm(UUID attemptId, UUID promiseId, PhotoObjectReader.PhotoObject uploaded, Instant now) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            boolean participating = lockParticipant(promiseId);
            if (!Boolean.TRUE.equals(lockUploading(attemptId))) return false;
            if (!lockActivePromise(promiseId) || !participating) return false;
            jdbc.update("update auth_attempt set upload_lease_until = null where id = ?", attemptId);
            enqueue(attemptId, promiseId, uploaded, now);
            return true;
        }));
    }

    /** 판정 작업을 만들고 커밋 후 즉시 판정을 요청한다. 호출한 쪽의 트랜잭션 안에서 실행한다. */
    void enqueue(UUID attemptId, UUID promiseId, PhotoObjectReader.PhotoObject uploaded, Instant now) {
        jdbc.update("""
                insert into photo_evaluation_job(auth_attempt_id, promise_id, lifecycle_status, next_attempt_at)
                select id, promise_id, 'READY', ?
                  from auth_attempt
                 where id = ? and promise_id = ? and processing_status = 'Evaluating'
                   and upload_lease_until is null
                on conflict (auth_attempt_id) do nothing
                """, timestamp(now), attemptId, promiseId);
        // 커밋 후에만 전달된다(롤백되면 판정을 시작하지 않음). 이미 처리 중·완료된 작업이면 받는 쪽이 아무것도 하지 않는다.
        events.publishEvent(new PhotoEvaluationRequested(attemptId, uploaded));
    }

    /**
     * 업로드하지 못한 예약을 정리한다. 다시 찍을 수 있으면(T+30 전) 예약을 지워 재제출을 허용하고,
     * 마감이 지났으면 시스템 오류로 접수하지 못한 것이므로 기술 실패로 닫는다(D04, 인증 미완료와 분리).
     * 이미 판정 대상으로 확정된 사진이면 아무것도 바꾸지 않는다. 그 밖에는 저장소에 남았을 사진을 삭제 대상으로 남긴다.
     */
    public void abandon(UUID attemptId, UUID promiseId, UUID assetId, String storageKey, Instant now) {
        Boolean assetKnown = tx.execute(status -> {
            boolean participating = lockParticipant(promiseId);
            Boolean uploading = lockUploading(attemptId);
            // 이미 판정 대상으로 확정된 사진은 약속을 잠그지 않고 끝낸다.
            if (Boolean.FALSE.equals(uploading) && !closedAsUploadFailure(attemptId)) return true;
            boolean active = lockActivePromise(promiseId) && participating;
            // 잠금을 기다리는 사이 마감을 넘길 수 있으므로 잠근 뒤의 시각으로 판단한다(PR #60 리뷰). 시계는 뒤로 가지 않게 한다.
            Instant lockedAt = clock.instant();
            Instant decidedAt = lockedAt.isAfter(now) ? lockedAt : now;
            if (Boolean.TRUE.equals(uploading)) release(attemptId, promiseId, active, decidedAt);
            return markForDeletion(assetId, decidedAt);
        });
        // 운영자 초기화 등으로 메타데이터가 사라지면 삭제 작업이 찾을 수 없으므로 여기서 지운다.
        if (Boolean.FALSE.equals(assetKnown) && writer != null && storageKey != null) {
            try { writer.delete(storageKey); } catch (RuntimeException ignored) { }
        }
    }

    /** 서버가 업로드 중 멈춰 남은 예약을 정리한다. */
    @Scheduled(fixedDelayString = "${dodu.photo-upload.sweep-delay-ms:30000}")
    public void sweepScheduled() {
        sweepExpired(clock.instant());
    }

    public int sweepExpired(Instant now) {
        List<Expired> expired = jdbc.query("""
                select id, promise_id, photo_asset_id from auth_attempt
                 where upload_lease_until <= ? and processing_status = 'Evaluating'
                 order by upload_lease_until
                 limit 50
                """, (rs, i) -> new Expired(rs.getObject("id", UUID.class), rs.getObject("promise_id", UUID.class),
                        rs.getObject("photo_asset_id", UUID.class)), timestamp(now));
        int swept = 0;
        for (Expired row : expired) {
            try {
                abandon(row.attemptId(), row.promiseId(), row.assetId(), null, now);
                swept++;
            } catch (RuntimeException failed) {
                // 예외 내용에 사진·접근정보가 섞이지 않도록 종류만 남긴다. 예약은 남아 다음 실행에서 다시 처리한다.
                log.warn("DODU_PHOTO_UPLOAD stage=SWEEP code=FAILED type={} attempt={}",
                        failed.getClass().getSimpleName(), row.attemptId());
            }
        }
        return swept;
    }

    private void release(UUID attemptId, UUID promiseId, boolean active, Instant now) {
        Instant scheduledAt = jdbc.queryForObject("select scheduled_at from promise where id = ?",
                Timestamp.class, promiseId).toInstant();
        boolean retakeAllowed = now.isBefore(scheduledAt.plus(InterventionWindowPolicy.AUTHENTICATION_WINDOW));
        if (!active || retakeAllowed) {
            jdbc.update("delete from auth_attempt where id = ?", attemptId);
            return;
        }
        jdbc.update("""
                update auth_attempt
                   set processing_status = 'TechFailed', decision_result = 'TechFailed',
                       technical_error_type = ?, decided_at = ?, upload_lease_until = null
                 where id = ?
                """, UPLOAD_FAILED, timestamp(now), attemptId);
        jdbc.update("""
                update promise set lifecycle_status = 'Closed', final_outcome = 'TechFailed',
                       closed_at = ?, updated_at = ?
                 where id = ? and lifecycle_status not in ('AuthCompleted', 'Cancelled')
                   and final_outcome is distinct from 'Withdrawn'
                """, timestamp(now), timestamp(now), promiseId);
    }

    /** 정리 작업이 먼저 기술 실패로 닫은 뒤 늦게 끝난 업로드인지 확인한다. */
    private boolean closedAsUploadFailure(UUID attemptId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists(select 1 from auth_attempt where id = ? and technical_error_type = ?)
                """, Boolean.class, attemptId, UPLOAD_FAILED));
    }

    /** 삭제 작업이 업로드 도착 전에 이미 지운 것으로 표시했더라도 다시 지우도록 deleted_at을 되돌린다. */
    private boolean markForDeletion(UUID assetId, Instant now) {
        Timestamp due = timestamp(now.plus(ABANDONED_PHOTO_GRACE));
        return jdbc.update("""
                update photo_asset
                   set delete_due_at = ?, deleted_at = null
                 where id = ?
                """, due, assetId) == 1;
    }

    /** 참가자를 잠그고 철회하지 않았는지 알려 준다. */
    private boolean lockParticipant(UUID promiseId) {
        String participantStatus = jdbc.query("""
                select part.lifecycle_status
                  from promise p
                  join participant part on part.id = p.participant_id
                 where p.id = ?
                 for share of part
                """, (ResultSetExtractor<String>) rs -> rs.next() ? rs.getString(1) : null, promiseId);
        return participantStatus != null && !"Withdrawn".equals(participantStatus);
    }

    /** attempt를 잠그고 아직 업로드 중인 예약인지 알려 준다. 없으면 null. */
    private Boolean lockUploading(UUID attemptId) {
        return jdbc.query("""
                select upload_lease_until is not null and processing_status = 'Evaluating'
                  from auth_attempt where id = ? for update
                """, (ResultSetExtractor<Boolean>) rs -> rs.next() ? rs.getBoolean(1) : null, attemptId);
    }

    /** 약속을 잠그고 아직 진행 중인 약속인지 알려 준다. */
    private boolean lockActivePromise(UUID promiseId) {
        String promiseStatus = jdbc.query("select lifecycle_status from promise where id = ? for update",
                (ResultSetExtractor<String>) rs -> rs.next() ? rs.getString(1) : null, promiseId);
        return promiseStatus != null && !"Closed".equals(promiseStatus) && !"Cancelled".equals(promiseStatus);
    }

    private static Timestamp timestamp(Instant instant) { return Timestamp.from(instant); }

    private record Expired(UUID attemptId, UUID promiseId, UUID assetId) { }
}
