package com.safelaw.domain

import com.safelaw.domain.repository.DbRepository
import com.safelaw.domain.repository.SlmRepository
import com.safelaw.domain.state.GenerationStage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AskLegalQuestionUseCase(
    private val db: DbRepository,
    private val slm: SlmRepository,
){

    private val answerMutex = Mutex()

    suspend fun getGroundingData(question: String): String {
        val searchHits = db.vectorSearch(question)
        return db.findGroundingDataFromServer(searchHits.map { it.caseId }).precedents
    }

    suspend fun ask(
        question: String,
        history: List<ChatTurn> = emptyList(),
        onStage: (GenerationStage) -> Unit = {},
        onToken: (String) -> Unit = {},
    ): String = answerMutex.withLock {
        onStage(GenerationStage.CLASSIFYING_QUESTION)
        when (slm.classifyQuestion(question, history.lastOrNull()?.question)) {
            QuestionRoute.GENERAL -> {
                onStage(GenerationStage.GENERATING_ANSWER)
                return@withLock slm.generateGeneralAnswer(question, history, onToken)
            }
            QuestionRoute.CLARIFY ->
                return@withLock "어떤 상황에 대해 어떤 점이 궁금한지 조금 더 구체적으로 알려주시겠어요?"
            QuestionRoute.LEGAL -> Unit
        }

        // "그럼 형량은?"처럼 앞 질문에 기대는 질문도 맞는 판례를 찾도록, 직전 질문을 붙여서 검색한다.
        val searchQuery = history.lastOrNull()
            ?.let { "${it.question.take(SEARCH_CONTEXT_CHARS)} $question" }
            ?: question

        // DB에서 벡터 검색 후 서버에서 grounding 데이터 조회
        val searchHits = db.vectorSearch(searchQuery, onStage)
        val groundingData = db.findGroundingDataFromServer(searchHits.map { it.caseId })


        // 질문과 grounding 데이터, 최근 대화를 기반으로 모델 추론
        slm.generateAnswer(
            question = question,
            groundingData = groundingData,
            onToken = onToken,
            history = history,
            onStage = onStage,
        )
    }

    companion object {
        // 검색어에 붙일 직전 질문 길이 (너무 길면 지금 질문의 뜻이 묻힘)
        private const val SEARCH_CONTEXT_CHARS = 100
    }
}
