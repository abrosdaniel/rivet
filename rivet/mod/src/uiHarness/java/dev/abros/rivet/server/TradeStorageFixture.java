package dev.abros.rivet.server;

import java.nio.file.Files;
import java.nio.file.Path;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;

/** Explicit isolated native-file/worker checks. Not the Q05 game inventory/entity crash matrix. */
@EventBusSubscriber(modid = "rivet")
public final class TradeStorageFixture {
    @SubscribeEvent public static void started(net.neoforged.neoforge.event.server.ServerStartedEvent event) {
        if (!"true".equals(System.getenv("RIVET_TRADE_STORAGE_FIXTURE"))) return;
        Path root = event.getServer().getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("rivet-trade-storage-fixture");
        var worker = new Thread(() -> {
            try {
                if (Files.exists(root)) throw new IllegalStateException("Trade storage fixture requires a fresh isolated world");
                Files.createDirectory(root);
                new TradePlayerReceiptsChecks(root.resolve("nbt-baseline")).missingFileIsNotAnEmptyReceiptButDecodedLegacyBaselineIs();
                new TradePlayerReceiptsChecks(root.resolve("nbt-all")).enumerationIncludesOfflinePlayersAndPreservesTheirExactReceipts();
                new TradePlayerReceiptsChecks(root.resolve("nbt-interrupted")).interruptedNativeSaveIsNeverUsedAsTheAuthoritativePlayerReceipt();
                new TradePlayerReceiptsChecks(root.resolve("nbt-malformed")).malformedCompoundAndNonStringReceiptCannotBecomeAnEmptyBaseline();
                new TradePlayerReceiptsChecks(root.resolve("nbt-bounds")).invalidNamesAndOversizedFilesFailBeforeDecoding();
                new ServerTradeStorageChecks(root.resolve("pending")).pendingTransferRejectsNormalHydrationAndCompletionUsesThePhysicalNbtReceipt();
                new ServerTradeStorageChecks(root.resolve("missing")).missingBaselineRefusesPreparationAndLeavesTheDraftEmpty();
                new ServerTradeStorageChecks(root.resolve("shutdown")).stoppedWorkerRetainsItsRepositoryUntilTheActualOperationExits();
                new ServerTradeStorageChecks(root.resolve("replacement")).replacementWorkerCannotCloseTheOriginalOwnersRepositoryBeforeItsFinally();
                new ServerTradeStorageChecks(root.resolve("reservation")).commandReservationRejectsNormalWorkUntilGameAuthorization();
                new ServerTradeStorageChecks(root.resolve("startup")).failedStartupRetainsOwnerBeforeActiveIsAssigned(event.getServer());
                new ServerTradeStorageChecks(root.resolve("maintenance")).maintenanceCheckpointsTheRealThresholdAndPreservesTheSelectedDeal();
                System.out.println("RIVET_TRADE_STORAGE_NATIVE_OK checks=12");
            } catch (Throwable failure) {
                System.out.println("RIVET_TRADE_STORAGE_NATIVE_FAILED " + failure.getClass().getSimpleName()); failure.printStackTrace();
            } finally { event.getServer().execute(() -> event.getServer().halt(false)); }
        }, "Rivet trade storage fixture");
        worker.setDaemon(true); worker.start();
    }
}
