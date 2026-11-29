package com.jiejie.exam.grading;

import com.jiejie.exam.cache.StatsCache;
import com.jiejie.exam.domain.entity.ExamAnswer;
import com.jiejie.exam.domain.entity.ExamRecord;
import com.jiejie.exam.domain.mapper.ExamAnswerMapper;
import com.jiejie.exam.domain.mapper.ExamQuestionMapper;
import com.jiejie.exam.domain.mapper.ExamRecordMapper;
import com.jiejie.exam.exam.QuestionType;
import com.jiejie.exam.exam.RecordStatus;
import com.jiejie.exam.web.BusinessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 判分。
 *
 * <p>入口是"一份答卷"，产出是总分。逐题判分规则本身在 {@link GradingRule} 里（纯函数、已单测），
 * 这里只负责取数、循环、写回，不掺任何判断逻辑。
 *
 * <p>判分是 <b>幂等</b> 的：重复调用不会把分数加两遍。
 * 靠的是 {@code markGraded} 里 {@code WHERE status='submitted'} 这个条件 ——
 * 第二次调用时状态已经是 graded，影响行数为 0，抛异常让本次事务回滚。
 *
 * <p>判分是<b>成绩统计唯一的写点</b>（学生成绩从 NULL 变成具体值的那一刻），
 * 所以成绩统计缓存的失效也放在这里，见 {@link #evictStatsAfterCommit}。
 * 放在这里而不是放在各个调用方（MQ 消费者 / 定时收卷 / 交卷同步判分），
 * 是因为三条路径最终都汇到这个方法 —— 分开写迟早会漏掉一条。
 */
@Service
public class GradingService {

    /** 卷面上某道题的判分依据 */
    public record AnswerKey(QuestionType type, String answer, int score) {
    }

    private final ExamRecordMapper recordMapper;
    private final ExamAnswerMapper answerMapper;
    private final ExamQuestionMapper examQuestionMapper;
    private final StatsCache statsCache;

    public GradingService(ExamRecordMapper recordMapper,
                          ExamAnswerMapper answerMapper,
                          ExamQuestionMapper examQuestionMapper,
                          StatsCache statsCache) {
        this.recordMapper = recordMapper;
        this.answerMapper = answerMapper;
        this.examQuestionMapper = examQuestionMapper;
        this.statsCache = statsCache;
    }

    @Transactional
    public int grade(Long recordId) {
        ExamRecord record = recordMapper.selectById(recordId);
        if (record == null) {
            throw new BusinessException("答卷不存在: " + recordId);
        }
        RecordStatus status = RecordStatus.of(record.getStatus());
        if (status == RecordStatus.GRADED) {
            // 已经判过了：直接返回已有分数，不再算一遍
            return record.getScore() == null ? 0 : record.getScore();
        }
        if (status != RecordStatus.SUBMITTED) {
            throw new BusinessException("答卷尚未交卷，不能判分");
        }

        Map<Long, AnswerKey> keyMap = loadAnswerKey(record.getExamId());
        List<ExamAnswer> answers = answerMapper.listByRecord(recordId);

        int total = 0;
        for (ExamAnswer answer : answers) {
            AnswerKey key = keyMap.get(answer.getQuestionId());
            if (key == null) {
                // 题目已被老师从卷子里移除，但学生之前保存的作答还在。
                // 这种历史行不参与计分，也不删 —— 删了就查不到学生当时答了什么。
                continue;
            }
            GradingRule.Result r = GradingRule.grade(key.type(), key.answer(), answer.getUserAnswer(), key.score());
            answerMapper.updateGrade(answer.getId(), r.correct(), r.scoreGot());
            total += r.scoreGot();
        }
        // 卷子里有、但 exam_answer 里没有的题 = 学生没答，按 0 分计，不需要补一行

        int rows = recordMapper.markGraded(recordId, total);
        if (rows == 0) {
            // 并发下另一个消费者先判完了。抛异常让本次事务整体回滚，
            // 避免 exam_answer 被写两遍。以先到者为准。
            //
            // 用 AlreadyGradedException 而不是 BusinessException：这是**正常**的重复，
            // 不是故障。消费者对两者的处理相反（见该异常的类注释）。
            throw new AlreadyGradedException(recordId);
        }
        evictStatsAfterCommit(record.getExamId());
        return total;
    }

    /**
     * 分数写进去了，把这场考试的成绩统计缓存清掉。
     *
     * <p>为什么挂在「提交后」而不是当场清：本方法在事务里，markGraded 之后行还没提交。
     * 此刻清缓存的话，另一个老师的统计请求会立刻 miss，查库读到的仍是<b>旧</b>分数，
     * 然后把旧分数重新写进缓存 —— 于是缓存被「刷新」成了一个错误的值，
     * 一直错到 TTL 到期。挂在 afterCommit 上，清缓存时新分数已经可见，重建必然读到新值。
     *
     * <p>反过来，事务回滚（比如并发下抛 AlreadyGradedException）时 afterCommit 不会执行，
     * 缓存保持原样 —— 这与「库里其实没变」是一致的，不需要额外处理。
     *
     * <p>没有活跃事务时（比如单测直接调、或者将来有人关了事务）就当场清：
     * 此时没有「未提交的中间态」，早清晚清一样。
     */
    private void evictStatsAfterCommit(Long examId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            statsCache.evict(examId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                statsCache.evict(examId);
            }
        });
    }

    /**
     * 读出本场考试的"标准答案 + 每题分值"。
     *
     * <p>这里必须注意：MyBatis <b>不会</b>对 Map 类型的结果做下划线转驼峰，
     * 所以 SQL 里别名写成 {@code question_id} 就必须用 {@code question_id} 取，
     * 写成 {@code questionId} 会取到 null —— 这种错误不会报错，只会让总分变成 0。
     */
    private Map<Long, AnswerKey> loadAnswerKey(Long examId) {
        Map<Long, AnswerKey> map = new HashMap<>();
        for (Map<String, Object> row : examQuestionMapper.selectAnswerKey(examId)) {
            Long questionId = ((Number) row.get("question_id")).longValue();
            QuestionType type = QuestionType.of((String) row.get("type"));
            String answer = (String) row.get("answer");
            int score = ((Number) row.get("score")).intValue();
            map.put(questionId, new AnswerKey(type, answer, score));
        }
        return map;
    }
}
