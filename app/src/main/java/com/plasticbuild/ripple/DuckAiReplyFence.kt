package com.plasticbuild.ripple

/** An acknowledged visible Send owns one new Duck reply. No retry or history inference occurs here. */
internal class DuckAiReplyFence {
    data class Reply(val text: String, val complete: Boolean, val imagesPresent: Boolean)
    private var request: Long? = null
    private var document: Long? = null
    private var question = ""
    private var model = ""
    private var baseline = ""
    private var response: String? = null
    private var settled: Pair<String, String>? = null
    private var completed = false

    fun acknowledged(requestId: Long, documentId: Long, sentText: String, baselineResponse: String, expectedModel: String) {
        require(requestId > 0 && documentId > 0 && sentText.isNotBlank() && sentText.length <= 48_000 && expectedModel.isNotBlank())
        cancel()
        request=requestId;document=documentId;question=sentText.trim();baseline=baselineResponse;model=expectedModel
    }

    fun observe(requestId: Long, documentId: Long, value: DuckAiWebsiteContract.Observation): Reply? {
        if (completed || requestId != request || documentId != document) return null
        if (value.status != "READY" || value.latestUser.trim() != question || value.model != model || value.responseId.isBlank() || value.responseId == baseline) {
            settled=null
            return null
        }
        if (response == null) response=value.responseId
        if (response != value.responseId) { cancel();return null }
        if (value.answer.isBlank()) { settled=null;return null }
        val current=value.responseId to value.answer
        val done=value.done && settled==current
        settled=if (value.done) current else null
        if (done) completed=true
        return Reply(value.answer,done,value.imageCount>0)
    }

    fun cancel() { request=null;document=null;question="";model="";baseline="";response=null;settled=null;completed=false }
}
