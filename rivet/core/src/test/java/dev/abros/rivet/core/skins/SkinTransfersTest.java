package dev.abros.rivet.core.skins;

import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.concurrent.Executors;
import static org.junit.jupiter.api.Assertions.*;

class SkinTransfersTest {
    @Test void ownerAdmissionCoversIncompleteAndLeasedBytesUntilRelease()throws Exception{
        var budget=new SkinTransfers(400,8,100,200,2);
        budget.accept("a","first",100,0,new byte[50]);var second=budget.reserve("a","second",100);
        assertEquals(SkinTransfers.Problem.BUSY,assertThrows(SkinTransfers.TransferException.class,()->budget.reserve("a","third",33)).problem());
        var other=budget.reserve("b","other",100);assertEquals("b",other.owner());
        var first=budget.accept("a","first",100,50,new byte[50]);budget.clear();
        assertThrows(SkinTransfers.TransferException.class,()->budget.reserve("a","third",33));
        first.close();first.close();try(var third=budget.reserve("a","third",33)){assertEquals(233,budget.reservedBytes());}
        second.close();other.close();assertEquals(0,budget.activeCount());assertEquals(0,budget.reservedBytes());
    }
    @Test void changingOwnerMidTransferCannotMoveItsByteCharge()throws Exception{
        var budget=new SkinTransfers(400,8,100,100,1);budget.accept("a","first",100,0,new byte[50]);
        assertThrows(SkinTransfers.TransferException.class,()->budget.accept("b","first",100,50,new byte[50]));
        assertEquals(0,budget.reservedBytes());try(var next=budget.reserve("a","next",100)){assertEquals(100,budget.reservedBytes());}
    }
    @Test void totalBytesCoverPartialCompleteAndDownstreamWork() throws Exception {
        var budget = new SkinTransfers(100, 8, 100);
        assertNull(budget.accept("a", 60, 0, new byte[30]));
        assertEquals(60, budget.reservedBytes());
        var denied = assertThrows(SkinTransfers.TransferException.class,
                () -> budget.accept("b", 60, 0, new byte[30]));
        assertEquals(SkinTransfers.Problem.BUSY, denied.problem());
        var completed = budget.accept("a", 60, 30, new byte[30]);
        assertEquals(60, budget.reservedBytes());
        assertThrows(SkinTransfers.TransferException.class, () -> budget.reserve("disk", 60));
        budget.clear();
        assertEquals(60, budget.reservedBytes(), "Reset must still charge in-use decode bytes");
        completed.close();
        completed.close();
        assertEquals(0, budget.reservedBytes());
        assertEquals(0, budget.activeCount());
    }

    @Test void malformedChunkAbortsOnlyItsAssetAndDetectsChangedTotal() throws Exception {
        var budget = new SkinTransfers(1000, 8, 100);
        budget.accept("a", 60, 0, new byte[30]);
        budget.accept("b", 60, 0, new byte[30]);
        assertThrows(SkinTransfers.TransferException.class, () -> budget.accept("a", 61, 30, new byte[30]));
        assertEquals(60, budget.reservedBytes());
        try (var result = budget.accept("b", 60, 30, new byte[30])) {
            assertEquals(60, result.bytes().length);
        }
        assertEquals(0, budget.reservedBytes());
    }

    @Test void validatesBeforeAllocationAndPreservesExactBytes() throws Exception {
        var budget = new SkinTransfers(10000, 2, 8192);
        assertThrows(SkinTransfers.TransferException.class, () -> budget.accept("x", Integer.MAX_VALUE, 0, new byte[]{1}));
        assertThrows(SkinTransfers.TransferException.class, () -> budget.accept("x", 33, -1, new byte[]{1}));
        assertThrows(SkinTransfers.TransferException.class, () -> budget.accept("x", 33, Integer.MAX_VALUE, new byte[]{1}));
        assertEquals(0, budget.reservedBytes());
        byte[] first = new byte[4096], second = new byte[4096];
        Arrays.fill(first, (byte) 17); Arrays.fill(second, (byte) 19);
        budget.accept("x", 8192, 0, first);
        try (var complete = budget.accept("x", 8192, 4096, second)) {
            assertArrayEquals(first, Arrays.copyOfRange(complete.bytes(), 0, 4096));
            assertArrayEquals(second, Arrays.copyOfRange(complete.bytes(), 4096, 8192));
        }
    }

    @Test void assetCountAndLeasesRemainBoundedDuringConcurrentRelease() throws Exception {
        var budget = new SkinTransfers(1000, 1, 100);
        var first = budget.reserve("disk", 60);
        assertThrows(SkinTransfers.TransferException.class, () -> budget.reserve("next", 60));
        try (var worker = Executors.newSingleThreadExecutor()) {
            worker.submit(first::close).get();
        }
        assertThrows(IllegalStateException.class, first::bytes);
        try (var next = budget.reserve("next", 60)) {
            assertEquals(1, budget.activeCount());
        }
        assertEquals(0, budget.reservedBytes());
    }
}
