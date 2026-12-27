package com.jiejie.exam.exam;

import com.jiejie.exam.cache.PaperCache;
import com.jiejie.exam.domain.dto.PaperItem;
import com.jiejie.exam.domain.entity.Exam;
import com.jiejie.exam.domain.entity.ExamAnswer;
import com.jiejie.exam.domain.entity.ExamRecord;
import com.jiejie.exam.domain.mapper.ExamAnswerMapper;
import com.jiejie.exam.domain.mapper.ExamMapper;
import com.jiejie.exam.domain.mapper.ExamQuestionMapper;
import com.jiejie.exam.domain.mapper.ExamRecordMapper;
import com.jiejie.exam.grading.AlreadyGradedException;
import com.jiejie.exam.grading.GradingProducer;
import com.jiejie.exam.grading.GradingService;
import com.jiejie.exam.web.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 学生考试的主流程：进入考试 -> 看卷 -> 保存作答 -> 交卷 -> 看成绩。
 *
 * <p>这个服务里有两个容易被做错的判断，都在代码里显式写了出来：
 * <ol>
 *   <li><b>截止时间在进入时就固定</b>（见 {@link #computeDeadline}），
 *       并额外被考试窗口的 end_at 截断 —— 否则 9:50 进场的 60 分钟考试能考到 10:50，
 *       而 10:00 这场考试就该结束了。</li>
 *   <li><b>重复进入 / 重复交卷都靠数据库裁决</b>，不靠"先查一下有没有"。
 *       唯一键冲突和"影响行数为 0"是唯一的可靠信号。</li>
 * </ol>
 */
@Service
public class ExamSessionService {

    private static final Logger log = LoggerFactory.getLogger(ExamSessionService.class);

    /**
     * 进入考试的结果。serverTime 是给学生端对齐时钟用的。
     *
     * <p><b>status 是这份答卷当前的状态，不只是 "ongoing"。</b>
     * 重复进入时返回的是**原来那份**答卷 —— 如果它已经交了卷，这里拿到的就是
     * submitted/graded。调用方必须按 status 决定是进答题页还是跳成绩页：
     * 只看"拿到卷子了"就渲染答题界面的话，学生会在一个已经交掉的卷子上继续答题，
     * 而每一次保存都会被 saveAnswer 拒掉。卷面照样返回，是因为成绩页也要看原题。
     *
     * <p><b>answers 是「已经存进库里的作答」。</b>学生端每答一题就 saveAnswer 一次，
     * 但刷新页面时只会重新走这个接口 —— 不带回作答的话，前端只能把每道题都当成空白，
     * 学生看到一张全白的卷子，以为答案丢了，答题卡的「已答 0/10」和交卷弹窗里
     * 「还有 10 道题没有作答」也全是假的（库里其实都存着）。
     * 这和 ExamResultView 带 answers 是同一个理由：卷面和作答是两份数据，要一起给。
     */
    public record StartResult(Long recordId, Long examId, String status, LocalDateTime deadlineAt,
                              LocalDateTime serverTime, List<PaperItem> paper,
                              List<StudentAnswer> answers) {
    }

    public record StudentAnswer(Long questionId, String userAnswer) {
    }

    /** score 为 null 表示"已交卷，判分中" */
    public record SubmitResult(Long recordId, String status, Integer score) {
    }

    /**
     * 成绩页需要的东西。
     *
     * <p>{@code answers} 只有 questionId / userAnswer / correct / scoreGot —— 没有题干，
     * 所以单靠它渲染不出一张能看的成绩单。{@code paper} 带上原题（不含正确答案，
     * 用的是同一个 PaperItem），前端按 questionId 把两者对起来。
     *
     * <p>{@code examId} 是给前端跳回考试用的，顺带省掉一次查询。
     */
    public record ExamResultView(Long recordId, Long examId, Integer score, Integer passScore, String status,
                                 List<PaperItem> paper, List<ExamAnswer> answers) {
    }

    private final ExamMapper examMapper;
    private final ExamRecordMapper recordMapper;
    private final ExamAnswerMapper answerMapper;
    private final ExamQuestionMapper examQuestionMapper;
    private final PaperCache paperCache;
    private final GradingService gradingService;
    private final GradingProducer gradingProducer;
    private final Clock clock;
    private final boolean asyncGrading;

    public ExamSessionService(ExamMapper examMapper,
                              ExamRecordMapper recordMapper,
                              ExamAnswerMapper answerMapper,
                              ExamQuestionMapper examQuestionMapper,
                              PaperCache paperCache,
                              GradingService gradingService,
                              GradingProducer gradingProducer,
                              Clock clock,
                              @Value("${exam.grading.async}") boolean asyncGrading) {
        this.examMapper = examMapper;
        this.recordMapper = recordMapper;
        this.answerMapper = answerMapper;
        this.examQuestionMapper = examQuestionMapper;
        this.paperCache = paperCache;
        this.gradingService = gradingService;
        this.gradingProducer = gradingProducer;
        this.clock = clock;
        this.asyncGrading = asyncGrading;
    }

    // ---------------- 进入考试 ----------------

    /**
     * 进入考试。已经进入过的（刷新页面、换设备）直接返回原答卷，不会重开一份。
     */
    public StartResult start(Long examId, Long userId) {
        Exam exam = examMapper.selectById(examId);
        if (exam == null) {
            throw new BusinessException("考试不存在: " + examId);
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (!ExamStatus.PUBLISHED.code().equals(exam.getStatus())) {
            throw new BusinessException("该考试未发布，不能进入");
        }
        if (now.isBefore(exam.getStartAt())) {
            throw new BusinessException("考试尚未开始");
        }
        if (!now.isBefore(exam.getEndAt())) {
            throw new BusinessException("考试已结束");
        }

        ExamRecord existing = recordMapper.findByExamAndUser(examId, userId);
        if (existing != null) {
            return new StartResult(existing.getId(), examId, existing.getStatus(),
                    existing.getDeadlineAt(), now, loadPaper(examId),
                    toStudentAnswers(answerMapper.listByRecord(existing.getId())));
        }

        LocalDateTime deadline = computeDeadline(now, exam.getDurationMinutes(), exam.getEndAt());
        ExamRecord record = new ExamRecord();
        record.setExamId(examId);
        record.setUserId(userId);
        record.setStatus(RecordStatus.ONGOING.code());
        record.setStartedAt(now);
        record.setDeadlineAt(deadline);
        try {
            recordMapper.insert(record);
        } catch (DuplicateKeyException e) {
            // 并发进入：另一个请求先插进去了。唯一键替我们做了互斥，
            // 这里只要把已有的那份读出来返回即可。
            ExamRecord again = recordMapper.findByExamAndUser(examId, userId);
            if (again == null) {
                throw e;
            }
            return new StartResult(again.getId(), examId, again.getStatus(),
                    again.getDeadlineAt(), now, loadPaper(examId),
                    toStudentAnswers(answerMapper.listByRecord(again.getId())));
        }
        // 刚插进去的答卷必然没有作答，不必再查一次库
        return new StartResult(record.getId(), examId, RecordStatus.ONGOING.code(),
                deadline, now, loadPaper(examId), List.of());
    }

    /**
     * 计算应截止时刻：开始时间 + 时长，但<b>不会超过考试窗口的结束时间</b>。
     *
     * <p>写成静态方法是为了能被单测直接钉住 —— 这段逻辑错了会让学生凭空多出考试时间，
     * 而且只在"考试快结束时才进场"这种边缘情况下才暴露，靠手点很难复现。
     */
    static LocalDateTime computeDeadline(LocalDateTime startedAt, int durationMinutes, LocalDateTime examEndAt) {
        LocalDateTime byDuration = startedAt.plusMinutes(durationMinutes);
        return examEndAt.isBefore(byDuration) ? examEndAt : byDuration;
    }

    // ---------------- 取卷面 ----------------

    /**
     * 学生自己取卷面：<b>先证明他确实进过这场考试</b>，再给卷子。
     *
     * <p>原来这里只有一个 {@code paper(examId)}，谁登录着都能传一个 examId 把卷子拿走 ——
     * 包括还没开考的那场（考试计划明天上午开，今天就能把题看完）。
     * 这不是「拿到别人的数据」那么轻，它直接毁掉一场考试。
     *
     * <p>判据用「有没有自己的答卷」而不是「考试是不是 published + 在时间窗内」：
     * 答卷只有在 {@code start()} 通过那三道校验之后才可能存在，
     * 所以存在一份自己的答卷，等价于「他当时合法地进场了」。
     * 这样也不必再抄一遍时间窗判断，少一处会写歪的地方。
     *
     * <p>不区分「考试不存在」和「你没进过」：两种都回 403 同一条消息。
     * 分开回答等于送攻击者一个探测 examId 有没有效的接口，
     * 和 {@link ExamAccess} 那边的口径一致。
     */
    public List<PaperItem> paperForStudent(Long examId, Long userId) {
        ExamRecord record = recordMapper.findByExamAndUser(examId, userId);
        if (record == null) {
            throw new BusinessException(403, "还没有进入这场考试，不能取卷面: " + examId);
        }
        return loadPaper(examId);
    }

    /**
     * 真正读卷面（带缓存）。<b>不做权限判断</b> —— 调用方必须先确认调用者有权看。
     *
     * <p>包级可见而不是 private：单测要直接钉缓存行为（命中 / 未命中 / 抢不到锁）。
     * 对外只暴露 {@link #paperForStudent}，因为 start / result / saveAnswer
     * 都已经各自校验过身份了，它们走这条内部路径。
     */
    List<PaperItem> loadPaper(Long examId) {
        List<PaperItem> cached = paperCache.get(examId);
        if (cached != null) {
            return cached;
        }
        String token = paperCache.tryLock(examId, 10);
        if (token == null) {
            // 没抢到重建锁：说明别人正在重建。再读一次缓存，
            // 还是没有就直接查库 —— 宁可多一次查询，也不能让学生拿不到卷子。
            List<PaperItem> again = paperCache.get(examId);
            return again != null ? again : examQuestionMapper.selectPaper(examId);
        }
        try {
            // 双重检查：抢到锁之后要再读一次，可能上一个持有者刚写完
            List<PaperItem> again = paperCache.get(examId);
            if (again != null) {
                return again;
            }
            List<PaperItem> paper = examQuestionMapper.selectPaper(examId);
            paperCache.put(examId, paper);
            return paper;
        } finally {
            paperCache.unlock(examId, token);
        }
    }

    // ---------------- 保存作答 ----------------

    /**
     * 保存（覆盖）一道题的作答。学生端每答一题就自动保存一次，所以这里是 upsert。
     */
    @Transactional
    public void saveAnswer(Long recordId, Long userId, Long questionId, String answer) {
        // 事务内先锁住答卷行，交卷的条件 UPDATE 必须等待这次保存完成。
        // 锁内重新读取状态，避免普通读取后答卷被另一请求交掉再写入答案。
        ExamRecord record = recordMapper.selectByIdForUpdate(recordId);
        if (record == null) {
            throw new BusinessException("答卷不存在: " + recordId);
        }
        if (!record.getUserId().equals(userId)) {
            throw new BusinessException(403, "无权访问他人答卷");
        }
        if (!RecordStatus.ONGOING.code().equals(record.getStatus())) {
            throw new BusinessException("答卷已提交，不能再修改作答");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (!now.isBefore(record.getDeadlineAt())) {
            throw new BusinessException("考试时间已结束，无法保存作答");
        }
        if (!paperQuestionIds(record.getExamId()).contains(questionId)) {
            // 不让客户端往答卷里塞卷子上没有的题 —— 否则总分会被凭空抬高
            throw new BusinessException("该题不在本场试卷中: " + questionId);
        }
        answerMapper.upsert(recordId, questionId, answer == null || answer.isBlank() ? null : answer);
    }

    // ---------------- 交卷 ----------------

    public SubmitResult submit(Long recordId, Long userId) {
        ExamRecord record = requireOwnRecord(recordId, userId);
        RecordStatus status = RecordStatus.of(record.getStatus());

        if (status == RecordStatus.GRADED) {
            return new SubmitResult(recordId, status.code(), record.getScore());
        }
        if (status == RecordStatus.SUBMITTED) {
            // 已经交过卷，判分可能还在队列里。重复点击不该报错，也不该重新判
            return new SubmitResult(recordId, status.code(), null);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        // 用时按"开始 → 应截止"记，和 AutoSubmitJob 一个口径：
        // 学生答完不点交卷、过半小时才回来点，那半小时不是答题时间。
        // 用 min(now, deadline) 而不是直接取 deadline：正常交卷（now < deadline）
        // 记的是真实用时，只有超时才被夹到 deadline。
        LocalDateTime usedUntil = now.isAfter(record.getDeadlineAt()) ? record.getDeadlineAt() : now;
        int seconds = (int) Math.max(0, Duration.between(record.getStartedAt(), usedUntil).toSeconds());
        int rows = recordMapper.markSubmitted(recordId, now, seconds);
        if (rows == 0) {
            // 并发重复交卷：另一个请求已经把状态改走了。以先到者为准
            ExamRecord again = recordMapper.selectById(recordId);
            return new SubmitResult(recordId, again.getStatus(), again.getScore());
        }

        if (asyncGrading) {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                // 若将来外层给 submit 加上 @Transactional，必须等提交后再投递 MQ：
                // 事务内提前发消息，消费者可能抢在提交前读到 ongoing 状态而报错进死信；
                // 事务回滚时 afterCommit 也不会触发，避免发出一份幽灵判分任务。
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        dispatchAsyncOrSync(recordId);
                    }
                });
                return new SubmitResult(recordId, RecordStatus.SUBMITTED.code(), null);
            }
            if (gradingProducer.trySend(recordId)) {
                return new SubmitResult(recordId, RecordStatus.SUBMITTED.code(), null);
            }
        }
        return gradeSynchronously(recordId);
    }

    /** 事务提交后的异步投递；MQ 不可用时就地降级同步判分（失败则留给 sweep 重判）。 */
    private void dispatchAsyncOrSync(Long recordId) {
        if (!gradingProducer.trySend(recordId)) {
            gradeSynchronously(recordId);
        }
    }

    /**
     * 没配 MQ、或 Broker 不可用：降级成同步判分，慢但结果一致。
     * 判分抛异常不能把交卷变成 500：markSubmitted 已经提交，
     * 答卷就是 submitted，GradingSweepJob 的扫漏会把它捞出来重判。
     */
    private SubmitResult gradeSynchronously(Long recordId) {
        try {
            int score = gradingService.grade(recordId);
            return new SubmitResult(recordId, RecordStatus.GRADED.code(), score);
        } catch (AlreadyGradedException e) {
            ExamRecord again = recordMapper.selectById(recordId);
            return new SubmitResult(recordId, again.getStatus(), again.getScore());
        } catch (Exception e) {
            log.error("sync grading failed after submit, recordId={}", recordId, e);
            return new SubmitResult(recordId, RecordStatus.SUBMITTED.code(), null);
        }
    }

    // ---------------- 查成绩 ----------------

    public ExamResultView result(Long recordId, Long userId) {
        ExamRecord record = requireOwnRecord(recordId, userId);
        if (!RecordStatus.GRADED.code().equals(record.getStatus())) {
            throw new BusinessException("还没判完，请稍后再看");
        }
        Exam exam = examMapper.selectById(record.getExamId());
        Integer passScore = exam == null ? null : exam.getPassScore();
        return new ExamResultView(recordId, record.getExamId(), record.getScore(), passScore,
                record.getStatus(), loadPaper(record.getExamId()), answerMapper.listByRecord(recordId));
    }

    // ---------------- 内部 ----------------

    private static List<StudentAnswer> toStudentAnswers(List<ExamAnswer> answers) {
        return answers.stream()
                .map(a -> new StudentAnswer(a.getQuestionId(), a.getUserAnswer()))
                .toList();
    }

    private ExamRecord requireOwnRecord(Long recordId, Long userId) {
        ExamRecord record = recordMapper.selectById(recordId);
        if (record == null) {
            throw new BusinessException("答卷不存在: " + recordId);
        }
        if (!record.getUserId().equals(userId)) {
            // 不返回 404 而是 403：答卷确实存在，只是不是你的
            throw new BusinessException(403, "无权访问他人答卷");
        }
        return record;
    }

    private Set<Long> paperQuestionIds(Long examId) {
        return loadPaper(examId).stream().map(PaperItem::getId).collect(Collectors.toSet());
    }
}
