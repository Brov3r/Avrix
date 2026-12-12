package com.avrix.provider.zomboid.approval.ui;

import com.avrix.provider.zomboid.approval.ui.detail.ApprovalSectionElement;
import com.avrix.provider.zomboid.approval.ui.detail.ApprovalTextElement;

import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import java.util.ArrayList;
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
        try {
            var elements = ApprovalDetailPanel.class.getDeclaredField("elements");
            var lines = ApprovalTextElement.class.getDeclaredField("lines");
            var title = ApprovalSectionElement.class.getDeclaredField("title");
            elements.setAccessible(true);
            lines.setAccessible(true);
            title.setAccessible(true);
            List<String> result = new ArrayList<>();
            for (Object element : (List<?>) elements.get(panel)) {
                if (element instanceof ApprovalTextElement) {
                    for (Object line : (List<?>) lines.get(element)) {
                        result.add((String) line);
                    }
                } else if (element instanceof ApprovalSectionElement) {
                    result.add((String) title.get(element));
                }
            }
            return result;
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Cannot inspect the headless detail layout", failure);
        }
    }
}
