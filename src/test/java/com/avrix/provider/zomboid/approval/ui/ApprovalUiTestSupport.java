package com.avrix.provider.zomboid.approval.ui;

import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Provides bounded EDT assertions and snapshots of the custom-painted approval details.
 */
final class ApprovalUiTestSupport {
    private ApprovalUiTestSupport() {
    }

    static void onEdt(Runnable action) throws Exception {
        var task = new FutureTask<Void>(action, null);
        SwingUtilities.invokeLater(task);
        try {
            task.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Error error) {
                throw error;
            }
            throw new AssertionError("EDT action failed", failure.getCause());
        } finally {
            task.cancel(false);
        }
    }

    static SwingWorker<?, ?> inspectionWorker(ApprovalTable table, int entryIndex) {
        try {
            var workers = ApprovalTable.class.getDeclaredField("inspectionWorkers");
            workers.setAccessible(true);
            return (SwingWorker<?, ?>) ((Map<?, ?>) workers.get(table)).get(entryIndex);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Cannot observe the active inspection worker", failure);
        }
    }

    static List<String> contents(ApprovalDetailPanel panel) {
        panel.preferredHeight(1200);
        return panel.textContents();
    }
}
