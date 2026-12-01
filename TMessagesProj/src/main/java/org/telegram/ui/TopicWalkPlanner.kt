package org.telegram.ui

/**
 * Roidgram: request parameters and stop rule for walking a forum topic / thread with
 * messages.getReplies, kept Android-free so unit tests can run the whole walk against a
 * simulated thread. The simulation follows the client's own paging convention
 * (MessagesController load types): offset_id is the cursor, add_offset 0 pages toward
 * OLDER messages, a negative add_offset moves the window toward NEWER ones.
 * It cannot prove server behavior; that needs a live check.
 */
object TopicWalkPlanner {

    class Req(val offsetId: Int, val addOffset: Int, val limit: Int, val minId: Int)

    const val PAGE = 100

    /** What v3.6/v3.7 send today (ChatActivity selectBetweenTopicStep and selectAllStep). */
    fun legacyRequest(cursor: Int, minId: Int): Req =
        Req(cursor, if (cursor == 0) 0 else -PAGE, PAGE, minId)

    /** Next page toward older messages. cursor 0 = start at the newest message. */
    fun olderRequest(cursor: Int, minId: Int): Req = Req(cursor, 0, PAGE, minId)

    /** Only ids strictly between the two anchors are added; the anchors are already selected. */
    fun inRange(id: Int, begin: Int, end: Int): Boolean = id > begin && id < end

    /**
     * Same stop rule as ChatActivity: empty page, nothing real loaded, reached the first
     * anchor, or a non-initial page that did not move the cursor older and added nothing.
     */
    fun isDone(pageIsEmpty: Boolean, minIdInPage: Int?, cursor: Int, added: Int, begin: Int): Boolean {
        if (pageIsEmpty || minIdInPage == null) return true
        if (minIdInPage <= begin + 1) return true
        return cursor != 0 && minIdInPage >= cursor && added == 0
    }
}
