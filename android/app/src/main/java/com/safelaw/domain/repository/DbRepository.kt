package com.safelaw.domain.repository

import com.safelaw.domain.GroundingData
import com.safelaw.domain.LegalSearchHit
import com.safelaw.domain.state.GenerationStage

interface DbRepository {
    suspend fun vectorSearch(
        question: String,
        onStage: (GenerationStage) -> Unit = {},
    ): List<LegalSearchHit>

    suspend fun findGroundingDataFromServer(
        caseIds: List<Long>,
    ): GroundingData
}