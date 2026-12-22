package com.beamio.app

/**
 * Decides what a native answer does when the accept cannot be built. Only `CREATE_NOT_APPROVED` (the SDK refused the
 * create as not approved, and the build already retried) ends the call explicitly. Every other reason keeps the page
 * fallback. Pure: no Android types.
 */
internal object NativeAnswerFailure {
    const val NOT_APPROVED = "CREATE_NOT_APPROVED"

    fun endsExplicitly(rejectCategory: String?): Boolean = rejectCategory == NOT_APPROVED
}
