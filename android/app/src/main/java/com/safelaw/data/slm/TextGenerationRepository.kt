package com.safelaw.data.slm

import android.content.Context
import com.safelaw.domain.ChatTurn
import com.safelaw.domain.GroundingData
import com.safelaw.domain.QuestionRoute
import com.safelaw.domain.repository.SlmRepository
import com.safelaw.domain.state.GenerationStage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

class TextGenerationRepository(
    context: Context,
    private val bridge: LlamaBridge = LlamaBridge(),
    private val postProcessor: LegalAnswerPostProcessor = LegalAnswerPostProcessor(),
) : SlmRepository {

    private val modelPlacement = ModelPlacement(context)
    private val inferenceProfile = InferenceProfile.forCurrentDevice()
    private val modelPreparationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val preparedModel = modelPreparationScope.async {
        modelPlacement.getLocalDevelopmentModel()
    }
    private var isModelLoaded = false

    override suspend fun classifyQuestion(
        question: String,
        previousQuestion: String?,
    ): QuestionRoute = withContext(Dispatchers.IO) {
        ensureModelLoaded()
        val prompt = """
            현재 요청을 분류하고 설명 없이 숫자 하나만 출력하세요.
            1: 법적 권리, 책임, 처벌, 위약금, 계약 효력 또는 분쟁 해결 절차를 묻는 질문.
            2: 일상 질문, 번역, 문장 편집 등 법적 판단을 요청하지 않는 질문.
            3: 질문의 대상이나 상황이 빠져 있어 앞 질문을 참고해도 판단할 수 없는 경우.
            현재 질문의 요청을 우선하고, "그럼"처럼 맥락에 기대는 질문은 앞 질문을 참고하세요.
            예시: 계약 중도 해지 시 위약금을 내야 해? → 1
            예시: [앞 질문: 폭행죄 처벌은?] 그럼 합의하면? → 1
            예시: [앞 질문: 파스타 만드는 법] 그럼 면은 언제 넣어? → 2
            예시: [앞 질문 없음] 그럼 뭘 하면 돼? → 3

            앞 질문: ${previousQuestion?.take(MAX_HISTORY_QUESTION_CHARS) ?: "없음"}
            현재 질문: $question
        """.trimIndent()
        when (generateText(prompt, maxTokens = 8, onToken = {}).trim()) {
            "1" -> QuestionRoute.LEGAL
            "2" -> QuestionRoute.GENERAL
            else -> QuestionRoute.CLARIFY
        }
    }

    override suspend fun generateGeneralAnswer(
        question: String,
        history: List<ChatTurn>,
        onToken: (String) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        ensureModelLoaded()
        generateWithHistory(question, null, onToken, history).trim()
    }

    override suspend fun generateAnswer(
        question: String,
        groundingData: GroundingData,
        onToken: (String) -> Unit,
        history: List<ChatTurn>,
        onStage: (GenerationStage) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        ensureModelLoaded()
        onStage(GenerationStage.GENERATING_ANSWER)

        val generatedModelAnswer = generateWithHistory(question, groundingData, onToken, history)
        onStage(GenerationStage.POST_PROCESSING)
        postProcess(
            generatedAnswer = generatedModelAnswer,
            groundingData = groundingData,
        )
    }

    private suspend fun generateWithHistory(
        question: String,
        groundingData: GroundingData?,
        onToken: (String) -> Unit,
        history: List<ChatTurn>,
    ): String {
        // 모델 추론 시행 (최근 대화를 넣되, 문맥 한도를 넘으면 오래된 대화부터 빼고 다시 시도)
        var turns = history.takeLast(MAX_HISTORY_TURNS)
        var generatedModelAnswer: String
        while (true) {
            generatedModelAnswer = modelInference(
                question = question,
                groundingData = groundingData,
                onToken = onToken,
                history = turns,
            )
            if (generatedModelAnswer != PROMPT_TOO_LONG || turns.isEmpty()) break
            turns = turns.drop(1)
        }

        return generatedModelAnswer
    }

    private suspend fun ensureModelLoaded() {
        if (isModelLoaded) {
            return
        }

        val modelFile = preparedModel.await()

        check(bridge.loadModel(modelFile.absolutePath)) {
            "GGUF 모델을 불러오지 못했습니다: ${modelFile.absolutePath}"
        }

        isModelLoaded = true
    }

    private suspend fun modelInference(
        question: String,
        groundingData: GroundingData?,
        onToken: (String) -> Unit,
        history: List<ChatTurn>,
    ): String {

        // 이전 대화는 맥락 파악용으로만 짧게 넣는다 (답변은 앞부분만 잘라 압축)
        val historySection = if (history.isEmpty()) {
            ""
        } else {
            val lines = history.joinToString("\n") { turn ->
                "사용자: ${turn.question.take(MAX_HISTORY_QUESTION_CHARS)}\n" +
                    "AI: ${turn.answer.take(MAX_HISTORY_ANSWER_CHARS)}"
            }
            "이전 대화 (현재 질문의 맥락을 이해하는 데만 참고하세요):\n$lines\n\n"
        }

        val prompt = if (groundingData == null) {
            "사용자의 질문에 한국어로 답변하세요.\n\n" +
                historySection + "질문:\n$question"
        } else {
            "다음 법률 근거만 사용하여 질문에 답변하세요.\n\n" +
                historySection + "법률 근거:\n${groundingData.precedents}\n\n질문:\n$question"
        }
        return generateText(prompt, inferenceProfile.maxTokens, onToken)
    }

    private fun generateText(prompt: String, maxTokens: Int, onToken: (String) -> Unit): String =
        bridge.generate(
            prompt = prompt,
            maxTokens = maxTokens,
            contextSize = inferenceProfile.contextSize,
            batchSize = inferenceProfile.batchSize,
            microBatchSize = inferenceProfile.microBatchSize,
            generationThreads = inferenceProfile.generationThreads,
            promptThreads = inferenceProfile.promptThreads,
            tokenCallback = LlamaBridge.TokenCallback { tokenBytes ->
                onToken(tokenBytes.toString(Charsets.UTF_8))
            },
        )

    private fun postProcess(
        generatedAnswer: String,
        groundingData: GroundingData,
    ): String = postProcessor.process(
        generatedAnswer = generatedAnswer,
        groundingData = groundingData,
    )

    companion object {
        // 프롬프트에 넣을 최근 대화 수와 길이 (문맥 한도 1,024~2,048토큰 안에 판례 5개와 함께 들어가도록)
        private const val MAX_HISTORY_TURNS = 3
        private const val MAX_HISTORY_QUESTION_CHARS = 150
        private const val MAX_HISTORY_ANSWER_CHARS = 200
        // llama_jni.cpp가 프롬프트가 문맥 한도를 넘을 때 돌려주는 문구
        private const val PROMPT_TOO_LONG = "Prompt is too long for the current context size."
    }

    fun release() {
        if (isModelLoaded) {
            bridge.releaseModel()
            isModelLoaded = false
        }
    }
}
