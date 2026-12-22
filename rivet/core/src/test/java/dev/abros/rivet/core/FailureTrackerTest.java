package dev.abros.rivet.core;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class FailureTrackerTest {
 @Test void suppressionPreservesFirstAndLatestOccurrencesAcrossLogWindows(){var tracker=new FailureTracker();var failure=new IllegalStateException("private");tracker.record("queue.read",failure,1000);var quiet=tracker.record("queue.read",failure,1500);assertEquals(1000,quiet.firstAt());assertEquals(1500,quiet.lastAt());assertEquals(1000,quiet.at());var next=tracker.record("queue.read",failure,62000);assertTrue(next.log());assertEquals(1000,next.firstAt());assertEquals(62000,next.lastAt());assertEquals(3,next.count());var row=tracker.snapshot().get(0).getAsJsonObject();assertEquals(1000,row.get("firstAt").getAsLong());assertEquals(62000,row.get("lastAt").getAsLong());assertFalse(row.toString().contains("private"));}
 @Test void repeatedErrorsShareIdAndNeverExposeExceptionMessage(){var tracker=new FailureTracker();var ex=new RuntimeException("password=secret");var first=tracker.record("community",ex,1000);var next=tracker.record("community",ex,2000);assertTrue(first.log());assertFalse(next.log());assertEquals(first.id(),next.id());assertFalse(tracker.snapshot().toString().contains("secret"));assertTrue(tracker.record("community",ex,61000).log());}
}
