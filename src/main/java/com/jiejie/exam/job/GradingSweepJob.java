package com.jiejie.exam.job;

import com.jiejie.exam.domain.mapper.ExamRecordMapper;
import com.jiejie.exam.grading.AlreadyGradedException;
import com.jiejie.exam.grading.GradingMetrics;
import com.jiejie.exam.grading.GradingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 定期处理"交过卷但没判分"的记录：刷新指标，并对少量记录做一次重判。
 *
 * <p>判分走的 MQ 消费者有意不把异常抛回 Broker（抛回去会无限重投），
 * 所以失败会留在 {@code status='submitted', score IS NULL}。
 * 这个任务先把数量写进 {@code exam_grading_unscored}，再取最多
 * {@link #RETRY_BATCH} 条调用一次 {@link GradingService#grade(Long)}。
 * 复用和 MQ 消费者同一个入口，判分幂等仍由 {@code markGraded} 的条件 UPDATE 兜底；
 * 单条失败只记日志和指标，不拖垮整轮，也不让调度线程退出。
 */
@Component
public class GradingSweepJob {

    private static final Logger log = LoggerFactory.getLogger(GradingSweepJob.class);
    private static final int RETRY_BATCH = 20;

    private final ExamRecordMapper recordMapper;
    private final GradingMetrics metrics;
    private final JobLock jobLock;
    private final GradingService gradingService;

    public GradingSweepJob(ExamRecordMapper recordMapper, GradingMetrics metrics, JobLock jobLock,
                           GradingService gradingService) {
        this.recordMapper = recordMapper;
        this.metrics = metrics;
        this.jobLock = jobLock;
        this.gradingService = gradingService;
    }

    @Scheduled(fixedDelayString = "${exam.grading.sweep-delay-ms}")
    public void run() {
        // TTL 30 秒：扫描 + 小批重判，正常应在毫秒级
        jobLock.runIfLocked("grading-sweep", 30, () -> {
            sweep();
            return null;
        });
    }

    private void sweep() {
        try {
            long unscored = recordMapper.countUnscored();
            metrics.refreshUnscored(unscored);
            if (unscored > 0) {
                log.warn("found {} unscored submitted record(s), see exam_grading_unscored", unscored);
                retryUnscored();
            }
        } catch (Exception e) {
            // 扫描任务本身失败不能把调度线程搞死 —— 下一轮 fixedDelay 还会再来
            log.error("grading sweep failed", e);
        }
    }

    private void retryUnscored() {
        List<Long> ids = recordMapper.findUnscoredSubmittedIds(RETRY_BATCH);
        for (Long recordId : ids) {
            try {
                gradingService.grade(recordId);
                log.info("grading sweep retried recordId={}", recordId);
            } catch (AlreadyGradedException e) {
                log.debug("grading sweep skipped (already graded), recordId={}", recordId);
            } catch (Exception e) {
                log.error("grading sweep retry failed, recordId={}", recordId, e);
                metrics.gradingFailed();
            }
        }
    }
}
