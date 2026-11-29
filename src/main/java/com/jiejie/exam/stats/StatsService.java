package com.jiejie.exam.stats;

import com.jiejie.exam.cache.StatsCache;
import com.jiejie.exam.domain.dto.ExamScoreStats;
import com.jiejie.exam.domain.dto.QuestionAccuracy;
import com.jiejie.exam.domain.dto.ScoreBucket;
import com.jiejie.exam.domain.mapper.ExamAnswerMapper;
import com.jiejie.exam.domain.mapper.ExamRecordMapper;
import com.jiejie.exam.exam.ExamAccess;
import com.jiejie.exam.exam.RecordStatus;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 老师端看成绩：概览、分布、逐题正确率、交卷进度。
 *
 * <p>四个入口都要先过 {@link ExamAccess#requireOwned}。成绩统计比别的接口更敏感 ——
 * 它把一场考试所有人的分数、每题正确率都摊开，而这本来只该给出题的那位老师看。
 * 原来这里唯一的校验是「考试存在」，也就是任何老师只要知道 examId
 * 就能看到别人那场考试的全班成绩。
 *
 * <p>概览/分布/逐题正确率走 {@link StatsCache}，交卷进度不走。
 * 判断顺序是<b>先鉴权、后读缓存</b>，这一点不能颠倒：缓存里没有「谁能看」这个维度，
 * 一旦让缓存命中提前返回，就等于用「缓存里有数」代替了归属校验。
 * 代价是每次请求仍会查一次 exam 表（主键查询），换来的是权限永远不会被缓存绕过。
 *
 * <p>为什么进度不缓存：它反映的是学生此刻在不在答题，几秒就变一次；
 * 而推动它变化的是定时收卷任务，那里没有请求线程可以顺便清缓存。
 * 缓存它只会让老师盯着一个不动的进度条。它只有三条走索引的 count，直查库很便宜。
 */
@Service
public class StatsService {

    public record Progress(long submitted, long ongoing) {
    }

    private final ExamRecordMapper recordMapper;
    private final ExamAnswerMapper answerMapper;
    private final ExamAccess examAccess;
    private final StatsCache statsCache;

    public StatsService(ExamRecordMapper recordMapper,
                        ExamAnswerMapper answerMapper,
                        ExamAccess examAccess,
                        StatsCache statsCache) {
        this.recordMapper = recordMapper;
        this.answerMapper = answerMapper;
        this.examAccess = examAccess;
        this.statsCache = statsCache;
    }

    public ExamScoreStats stats(Long examId, Long teacherId) {
        examAccess.requireOwned(examId, teacherId);
        ExamScoreStats cached = statsCache.getOverview(examId);
        if (cached != null) {
            return cached;
        }
        ExamScoreStats s = recordMapper.stats(examId);
        // 没人判分时这条 SQL 仍然返回一行（COUNT 是 0，而 AVG/MAX/MIN 是 NULL），
        // 这里把 total/passCount 补成明确的 0，让前端能直接显示「0 人参加」。
        //
        // 注意**不**给 avgScore/maxScore/minScore 填 0：没人交卷时「平均分 0」
        // 是假数据，会显示成一个真实存在的 0 分。它们保持 null，
        // 前端应该按 total == 0 判断「还没有成绩」，而不是看 avgScore 是不是 null。
        //
        // 补 0 之后才进缓存：缓存里存的必须是「接口真正会返回的那个对象」，
        // 否则命中缓存和未命中会返回两种形状，前端得分别处理。
        if (s == null || s.getTotal() == null || s.getTotal() == 0) {
            ExamScoreStats empty = new ExamScoreStats();
            empty.setTotal(0);
            empty.setPassCount(0);
            statsCache.putOverview(examId, empty);
            return empty;
        }
        statsCache.putOverview(examId, s);
        return s;
    }

    public List<ScoreBucket> distribution(Long examId, Long teacherId) {
        examAccess.requireOwned(examId, teacherId);
        List<ScoreBucket> cached = statsCache.getDistribution(examId);
        if (cached != null) {
            return cached;
        }
        List<ScoreBucket> rows = recordMapper.distribution(examId);
        // 空列表也要缓存（它是「一个分都没判」这个合法结论），但 null 表示缓存不可用，要回退成空列表
        List<ScoreBucket> result = rows == null ? List.of() : rows;
        statsCache.putDistribution(examId, result);
        return result;
    }

    public List<QuestionAccuracy> accuracy(Long examId, Long teacherId) {
        examAccess.requireOwned(examId, teacherId);
        List<QuestionAccuracy> cached = statsCache.getAccuracy(examId);
        if (cached != null) {
            return cached;
        }
        List<QuestionAccuracy> rows = answerMapper.accuracyByExam(examId);
        List<QuestionAccuracy> result = rows == null ? List.of() : rows;
        statsCache.putAccuracy(examId, result);
        return result;
    }

    public Progress progress(Long examId, Long teacherId) {
        examAccess.requireOwned(examId, teacherId);
        // submitted 和 graded 都算「已交」，判分只是时间问题
        long submitted = recordMapper.countByExamAndStatus(examId, RecordStatus.SUBMITTED.code())
                + recordMapper.countByExamAndStatus(examId, RecordStatus.GRADED.code());
        long ongoing = recordMapper.countByExamAndStatus(examId, RecordStatus.ONGOING.code());
        return new Progress(submitted, ongoing);
    }
}
