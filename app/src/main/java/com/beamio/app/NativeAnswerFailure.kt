package com.beamio.app

/**
 * Decides what a native answer does when the accept cannot be built. Only `CREATE_NOT_APPROVED` (the SDK refused the
 * create as not approved) ends the call explicitly. Every other reason keeps the page fallback. This build does not
 * retry the create: the SDK 0.2.61 refusal is final here, and the explicit end is valid only with an SDK that re-checks
 * the key verdict at accept (0.2.62, a hard precondition for shipping this shell; PLAN-H46 M2). Pure: no Android types.
 */
internal object NativeAnswerFailure {
    const val NOT_APPROVED = "CREATE_NOT_APPROVED"

    fun endsExplicitly(rejectCategory: String?): Boolean = rejectCategory == NOT_APPROVED
}
