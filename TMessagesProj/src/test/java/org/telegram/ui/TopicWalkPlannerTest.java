package org.telegram.ui;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Simulated multi-page topic walk. The fake thread follows the client paging convention
 * (add_offset 0 = older, negative = newer). Simulated coverage only, not live verification.
 */
public class TopicWalkPlannerTest {

    /** Thread of existing topic message ids (sparse: other topics' ids are simply absent). */
    private static class FakeThread {
        final List<Integer> desc = new ArrayList<>();
        int requests = 0;

        FakeThread(int count, int step) {
            for (int i = count; i >= 1; i--) desc.add(i * step);
        }

        List<Integer> page(TopicWalkPlanner.Req r) {
            requests++;
            int pos = 0;
            if (r.getOffsetId() != 0) {
                while (pos < desc.size() && desc.get(pos) >= r.getOffsetId()) pos++;
            }
            int from = pos + r.getAddOffset();
            int to = from + r.getLimit();
            if (from < 0) from = 0;
            if (to > desc.size()) to = desc.size();
            List<Integer> out = new ArrayList<>();
            for (int i = from; i < to; i++) {
                if (desc.get(i) > r.getMinId()) out.add(desc.get(i));
            }
            return out;
        }
    }

    private static class Result {
        TreeSet<Integer> selected = new TreeSet<>();
        int pages;
        boolean terminated;
    }

    private static Result walkBetween(FakeThread t, int begin, int end, boolean legacy) {
        Result res = new Result();
        res.selected.add(begin);
        res.selected.add(end);
        int cursor = end;
        for (int pages = 0; pages < 500; pages++) {
            TopicWalkPlanner.Req req = legacy ? TopicWalkPlanner.INSTANCE.legacyRequest(cursor, begin)
                    : TopicWalkPlanner.INSTANCE.olderRequest(cursor, begin);
            List<Integer> page = t.page(req);
            Integer min = null;
            int added = 0;
            for (int id : page) {
                if (min == null || id < min) min = id;
                if (TopicWalkPlanner.INSTANCE.inRange(id, begin, end) && res.selected.add(id)) added++;
            }
            res.pages = pages + 1;
            if (TopicWalkPlanner.INSTANCE.isDone(page.isEmpty(), min, cursor, added, begin)) {
                res.terminated = true;
                return res;
            }
            assertTrue("cursor must move older", min < cursor);
            cursor = min;
        }
        return res;
    }

    private static Result walkAll(FakeThread t, boolean legacy) {
        Result res = new Result();
        int cursor = 0;
        for (int pages = 0; pages < 500; pages++) {
            TopicWalkPlanner.Req req = legacy ? TopicWalkPlanner.INSTANCE.legacyRequest(cursor, 0)
                    : TopicWalkPlanner.INSTANCE.olderRequest(cursor, 0);
            List<Integer> page = t.page(req);
            Integer min = null;
            int added = 0;
            for (int id : page) {
                if (min == null || id < min) min = id;
                if (res.selected.add(id)) added++;
            }
            res.pages = pages + 1;
            if (TopicWalkPlanner.INSTANCE.isDone(page.isEmpty(), min, cursor, added, 0)) {
                res.terminated = true;
                return res;
            }
            if (!(cursor == 0 || min < cursor)) return res;
            cursor = min;
        }
        return res;
    }

    @Test
    public void olderWalkSelectsEveryIdBetweenAnchorsAcrossManyPages() {
        FakeThread t = new FakeThread(3000, 3); // ids 3..9000
        int begin = 300, end = 8700;
        Result r = walkBetween(t, begin, end, false);
        assertTrue(r.terminated);
        // topic ids are multiples of 3: strictly between begin and end, plus the two anchors
        int expectedBetween = (end - begin) / 3 - 1;
        assertEquals(expectedBetween + 2, r.selected.size());
        assertEquals(Integer.valueOf(begin), r.selected.first());
        assertEquals(Integer.valueOf(end), r.selected.last());
        assertTrue("pages " + r.pages, r.pages >= expectedBetween / 100 && r.pages <= expectedBetween / 100 + 3);
    }

    @Test
    public void olderWalkNeverAddsAnchorsTwiceOrOutsideTheRange() {
        FakeThread t = new FakeThread(500, 2);
        Result r = walkBetween(t, 100, 700, false);
        for (int id : r.selected) assertTrue(id >= 100 && id <= 700);
        assertTrue(r.terminated);
    }

    @Test
    public void adjacentAnchorsTerminateWithNothingAdded() {
        FakeThread t = new FakeThread(50, 1);
        Result r = walkBetween(t, 20, 21, false);
        assertTrue(r.terminated);
        assertEquals(2, r.selected.size());
    }

    @Test
    public void rangeSmallerThanOnePageTerminatesInOneOrTwoRequests() {
        FakeThread t = new FakeThread(1000, 1);
        Result r = walkBetween(t, 400, 450, false);
        assertTrue(r.terminated);
        assertEquals(51, r.selected.size());
        assertTrue(t.requests <= 2);
    }

    @Test
    public void legacyParametersStallUnderTheClientConvention() {
        // Documents the suspected v3.6/v3.7 bug: with add_offset -100 the window moves toward newer ids,
        // every result is outside the range and the walk stops with only the anchors selected.
        FakeThread t = new FakeThread(3000, 3);
        Result r = walkBetween(t, 300, 8700, true);
        assertTrue(r.terminated);
        assertEquals(2, r.selected.size());
        assertEquals(1, r.pages);
    }

    @Test
    public void selectAllOlderWalkReachesTheOldestMessage() {
        FakeThread t = new FakeThread(2974, 1); // the 2974-message topic from his screenshot
        Result r = walkAll(t, false);
        assertTrue(r.terminated);
        assertEquals(2974, r.selected.size());
        assertEquals(Integer.valueOf(1), r.selected.first());
        assertEquals(30, r.pages); // 29 full pages plus a final partial page
    }

    @Test
    public void legacySelectAllStopsAfterTheFirstBatch() {
        FakeThread t = new FakeThread(2974, 1);
        Result r = walkAll(t, true);
        assertEquals(100, r.selected.size());
        assertFalse(r.selected.contains(1));
    }

    @Test
    public void everyPageMovesTheCursorOlder() {
        FakeThread t = new FakeThread(1234, 1);
        int cursor = 0;
        int last = Integer.MAX_VALUE;
        for (int i = 0; i < 20; i++) {
            List<Integer> page = t.page(TopicWalkPlanner.INSTANCE.olderRequest(cursor, 0));
            if (page.isEmpty()) break;
            int min = page.get(page.size() - 1);
            assertTrue(min < last);
            last = min;
            cursor = min;
        }
    }
}
