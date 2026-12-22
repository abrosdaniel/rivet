package dev.abros.rivet.core.trade;

import dev.abros.rivet.core.TradeBook;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TradeMetadataMutationTest {
    final String a = UUID.randomUUID().toString(), b = UUID.randomUUID().toString();
    private TradeBook.Deal draft() { return new TradeBook().create(a, "Alice", b, "Bob", false, 10, 100, 1); }

    @Test void creationIsCanonicalEmptyAndDoesNotBorrowMutableInput() throws Exception {
        var draft = draft(); var command = TradeMetadataMutation.create(11, draft);
        draft.left.add(new TradeBook.Item("forged", 64));
        assertEquals(12, command.creation().ordinal()); assertTrue(command.creation().deal().left.isEmpty());
        var payload = command.payload(); payload.getAsJsonObject("change").addProperty("ordinal", 99);
        assertEquals(12, command.creation().ordinal());
        assertEquals(command.payload(), TradeMetadataMutation.decode(command.payload()).payload());
    }

    @Test void metadataCannotCreateItemsRewriteCreationOrderOrIgnoreFutureFields() throws Exception {
        var draft = draft(); draft.left.add(new TradeBook.Item("forged", 64));
        assertThrows(IOException.class, () -> TradeMetadataMutation.create(0, draft));
        var payload = TradeMetadataMutation.create(11, draft()).payload();
        payload.getAsJsonObject("change").addProperty("ordinal", 12.5);
        assertThrows(IOException.class, () -> TradeMetadataMutation.decode(payload));
        var future = TradeMetadataMutation.create(11, draft()).payload(); future.getAsJsonObject("change").addProperty("futureOwnership", true);
        assertThrows(IOException.class, () -> TradeMetadataMutation.decode(future));
    }

    @Test void controlsRequireExactBooleansDistinctStatesAndCanonicalIdentities() throws Exception {
        assertEquals(new TradeMetadataMutation.Control(a, b, false, true), TradeMetadataMutation.block(a, b, false, true).control());
        assertThrows(IOException.class, () -> TradeMetadataMutation.block(a, "", false, true));
        assertThrows(IOException.class, () -> TradeMetadataMutation.block(a, a, false, true));
        assertThrows(IOException.class, () -> TradeMetadataMutation.inbox(a, true, true));
        var payload = TradeMetadataMutation.inbox(a, true, false).payload(); payload.getAsJsonObject("change").addProperty("after", "false");
        assertThrows(IOException.class, () -> TradeMetadataMutation.decode(payload));
    }

    @Test void deliveryBatchesRejectDuplicatesBackwardsCountsAndOversizedInput() throws Exception {
        String key = a + ":" + UUID.randomUUID(); var receipt = new TradeMetadataMutation.Delivery(key, 1, 2);
        assertEquals(List.of(receipt), TradeMetadataMutation.delivered(List.of(receipt)).deliveries());
        assertThrows(IOException.class, () -> TradeMetadataMutation.delivered(List.of(receipt, receipt)));
        assertThrows(IOException.class, () -> TradeMetadataMutation.delivered(List.of(new TradeMetadataMutation.Delivery(key, 2, 2))));
        assertThrows(IOException.class, () -> TradeMetadataMutation.delivered(List.of()));
        assertThrows(IOException.class, () -> TradeMetadataMutation.delivered(java.util.Collections.nCopies(33, receipt)));
    }
}
