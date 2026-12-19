package com.avrix.provider.zomboid.approval.ui;

import com.avrix.provider.zomboid.approval.ApprovalLanguages;
import com.avrix.provider.zomboid.approval.ApprovalMessage;
import com.avrix.provider.zomboid.approval.ApprovalMessages;
import com.avrix.provider.zomboid.approval.MixinTargetInspector;
import com.avrix.provider.zomboid.approval.ZomboidApprovalEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.Action;
import javax.swing.JComponent;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.avrix.provider.zomboid.approval.ui.ApprovalUiTestSupport.contents;
import static com.avrix.provider.zomboid.approval.ui.ApprovalUiTestSupport.inspectionWorker;
import static com.avrix.provider.zomboid.approval.ui.ApprovalUiTestSupport.onEdt;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises approval model state, mouse selection, and background inspection without a top-level window.
 */
public class ApprovalTableHeadlessTest {

    @TempDir
    private Path directory;

    /**
     * Verifies that expanding rows preserves entry selection and that the row header toggles the right archive.
     *
     * @throws Exception if the EDT cannot execute the test
     */
    @Test
    public void shouldPreserveSelectionsAcrossExpansion() throws Exception {
        onEdt(() -> {
            var messages = new ApprovalMessages();
            var model = new ApprovalTableModel(List.of(entry("a"), entry("b")), messages,
                    (path, mixins) -> new MixinTargetInspector.Result(mixins, List.of(), List.of()));
            var table = new ApprovalTable(model, messages);
            try {
                var header = new ApprovalRowHeader(table, model);
                var selectAll = new ApprovalTriStateCheckBox(model);
                header.setSelectionChanged(selectAll::updateState);
                table.setRowHeader(header);
                table.setRowHeight(ApprovalTableModel.BASE_ROW_HEIGHT);
                model.toggleExpanded(0);
                table.updateRowHeights();
                assertThat(model.getRowCount()).isEqualTo(3);
                assertThat(model.isDetailRow(1)).isTrue();
                assertThat(model.entryIndex(2)).isEqualTo(1);

                int secondRowY = table.getCellRect(2, 0, true).y + 5;
                header.dispatchEvent(new MouseEvent(header, MouseEvent.MOUSE_PRESSED, System.currentTimeMillis(),
                        0, 20, secondRowY, 1, false, MouseEvent.BUTTON1));
                assertThat(model.isAllowed(0)).isFalse();
                assertThat(model.isAllowed(1)).isTrue();
                assertThat(selectAll.isSelected()).isFalse();

                model.toggleExpanded(0);
                assertThat(model.getRowCount()).isEqualTo(2);
                assertThat(model.decisions()).extracting(decision -> decision.allow()).containsExactly(false, true);
                selectAll.doClick(0);
                assertThat(model.allowedCount()).isEqualTo(2);
                selectAll.doClick(0);
                assertThat(model.allowedCount()).isZero();
            } finally {
                table.cancelInspections();
            }
        });
    }

    /**
     * Verifies that Space toggles the selected entry and Enter expands or collapses only entry rows on the EDT.
     *
     * @throws Exception if the EDT cannot execute the test
     */
    @Test
    public void shouldHandleKeyboardShortcutsOnEdt() throws Exception {
        onEdt(() -> {
            var messages = new ApprovalMessages();
            var model = new ApprovalTableModel(List.of(entry("a"), entry("b")), messages,
                    (path, mixins) -> new MixinTargetInspector.Result(mixins, List.of(), List.of()));
            var table = new ApprovalTable(model, messages);
            try {
                var header = new ApprovalRowHeader(table, model);
                var selectAll = new ApprovalTriStateCheckBox(model);
                header.setSelectionChanged(selectAll::updateState);
                table.setRowHeader(header);
                table.setRowHeight(ApprovalTableModel.BASE_ROW_HEIGHT);
                table.setRowSelectionInterval(0, 0);

                invokeKey(table, KeyEvent.VK_ENTER);
                assertThat(model.getRowCount()).isEqualTo(3);
                assertThat(model.isDetailRow(1)).isTrue();
                assertThat(model.entryIndex(2)).isEqualTo(1);
                assertThat(table.getSelectedRow()).isZero();

                invokeKey(table, KeyEvent.VK_SPACE);
                assertThat(model.isAllowed(0)).isTrue();
                assertThat(model.isAllowed(1)).isFalse();
                assertThat(selectAll.isSelected()).isFalse();
                assertThat(table.getSelectedRow()).isZero();

                invokeKey(table, KeyEvent.VK_ENTER);
                assertThat(model.getRowCount()).isEqualTo(2);
                assertThat(model.isExpanded(0)).isFalse();
                assertThat(table.getSelectedRow()).isZero();
                assertThat(model.decisions()).extracting(decision -> decision.allow())
                        .containsExactly(true, false);

                invokeKey(table, KeyEvent.VK_ENTER);
                table.setRowSelectionInterval(1, 1);
                invokeKey(table, KeyEvent.VK_SPACE);
                invokeKey(table, KeyEvent.VK_ENTER);
                assertThat(model.isAllowed(0)).isTrue();
                assertThat(model.isAllowed(1)).isFalse();
                assertThat(model.getRowCount()).isEqualTo(3);
                assertThat(model.isExpanded(0)).isTrue();

                table.setRowSelectionInterval(0, 0);
                invokeKey(table, KeyEvent.VK_ENTER);
                assertThat(model.getRowCount()).isEqualTo(2);
                assertThat(model.isExpanded(0)).isFalse();
                assertThat(model.decisions()).extracting(decision -> decision.allow())
                        .containsExactly(true, false);
            } finally {
                table.cancelInspections();
            }
        });
    }

    private static void invokeKey(ApprovalTable table, int keyCode) {
        Object actionKey = table.getInputMap(JComponent.WHEN_FOCUSED)
                .get(KeyStroke.getKeyStroke(keyCode, 0));
        assertThat(actionKey).as("InputMap binding for key %s", keyCode).isNotNull();
        Action action = table.getActionMap().get(actionKey);
        assertThat(action).as("ActionMap action for key %s", keyCode).isNotNull();
        action.actionPerformed(new ActionEvent(table, ActionEvent.ACTION_PERFORMED, ""));
    }

    /**
     * Verifies that slow inspection leaves the EDT responsive, is deduplicated, and refreshes the detail panel.
     *
     * @throws Exception if EDT coordination fails
     */
    @Test
    @Timeout(15)
    public void shouldInspectOffEdtAndRefreshDetails() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var responsive = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var workerFailure = new AtomicReference<Throwable>();
        var inspectedOnEdt = new AtomicBoolean();
        var tableRef = new AtomicReference<ApprovalTable>();
        var firstPanel = new AtomicReference<ApprovalDetailPanel>();
        var messages = new ApprovalMessages(ApprovalLanguages.detect(Locale.ENGLISH));
        var model = new ApprovalTableModel(List.of(entry("a")), messages, (path, mixins) -> {
            calls.incrementAndGet();
            inspectedOnEdt.set(SwingUtilities.isEventDispatchThread());
            started.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    workerFailure.set(new AssertionError("Test did not release inspection"));
                }
            } catch (InterruptedException e) {
                workerFailure.set(e);
                Thread.currentThread().interrupt();
            }
            return new MixinTargetInspector.Result(mixins, List.of("example.Target"), List.of());
        });
        try {
            onEdt(() -> {
                var table = new ApprovalTable(model, messages);
                tableRef.set(table);
                model.toggleExpanded(0);
                table.updateRowHeights();
                firstPanel.set(table.detailPanel(0));
                table.detailPanel(0);
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            onEdt(responsive::countDown);
            assertThat(responsive.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(inspectedOnEdt).isFalse();
            assertThat(calls).hasValue(1);
            assertThat(model.cachedInspection(0)).isEmpty();
            release.countDown();

            var refreshed = new AtomicBoolean();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!refreshed.get() && System.nanoTime() < deadline) {
                onEdt(() -> refreshed.set(model.cachedInspection(0).isPresent()
                        && tableRef.get().detailPanel(0) != firstPanel.get()));
                if (!refreshed.get()) {
                    Thread.sleep(10);
                }
            }
            assertThat(refreshed).isTrue();
            assertThat(model.cachedInspection(0).orElseThrow().targetClasses()).containsExactly("example.Target");
            assertThat(workerFailure.get()).isNull();
            onEdt(() -> {
                ApprovalDetailPanel completed = tableRef.get().detailPanel(0);
                String englishHeading = messages.get(ApprovalMessage.DETAIL_SECTION_METADATA);
                assertThat(contents(completed)).contains(englishHeading);
                messages.setLanguage(ApprovalLanguages.detect(Locale.of("ru")));
                tableRef.get().languageChanged();
                ApprovalDetailPanel translated = tableRef.get().detailPanel(0);
                assertThat(translated).isNotSameAs(completed);
                assertThat(contents(translated)).contains(messages.get(ApprovalMessage.DETAIL_SECTION_METADATA))
                        .doesNotContain(englishHeading);
            });
            assertThat(calls).hasValue(1);
        } finally {
            release.countDown();
            onEdt(() -> {
                if (tableRef.get() != null) {
                    tableRef.get().cancelInspections();
                }
            });
        }
    }

    /**
     * Verifies that closing the dialog cancels an active inspection and prevents new background work.
     *
     * @throws Exception if EDT coordination fails
     */
    @Test
    @Timeout(15)
    public void shouldCancelInspectionsAndPreventNewWork() throws Exception {
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var finished = new CountDownLatch(1);
        var doneOnEdt = new CountDownLatch(1);
        var workerFailure = new AtomicReference<Throwable>();
        var firstPanel = new AtomicReference<ApprovalDetailPanel>();
        var tableRef = new AtomicReference<ApprovalTable>();
        var messages = new ApprovalMessages();
        var model = new ApprovalTableModel(List.of(entry("a"), entry("b")), messages,
                (path, mixins) -> {
                    calls.incrementAndGet();
                    started.countDown();
                    try {
                        if (!release.await(10, TimeUnit.SECONDS)) {
                            workerFailure.set(new AssertionError("Test did not cancel inspection"));
                        }
                    } catch (InterruptedException e) {
                        interrupted.countDown();
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                    return new MixinTargetInspector.Result(mixins, List.of("example.Target"), List.of());
                });
        try {
            onEdt(() -> {
                var table = new ApprovalTable(model, messages);
                tableRef.set(table);
                model.toggleExpanded(0);
                table.updateRowHeights();
                firstPanel.set(table.detailPanel(0));
                var worker = inspectionWorker(table, 0);
                assertThat(worker).isNotNull();
                worker.addPropertyChangeListener(event -> {
                    if ("state".equals(event.getPropertyName()) && event.getNewValue() == SwingWorker.StateValue.DONE) {
                        if (!SwingUtilities.isEventDispatchThread()) {
                            workerFailure.set(new AssertionError("Worker completion notification must run on EDT"));
                        }
                        doneOnEdt.countDown();
                    }
                });
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

            onEdt(() -> tableRef.get().cancelInspections());
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(calls).hasValue(1);
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(doneOnEdt.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(workerFailure.get()).isNull();

            onEdt(() -> {
                assertThat(tableRef.get().detailPanel(0)).as("cancelled completion must not refresh the panel")
                        .isSameAs(firstPanel.get());
                tableRef.get().detailPanel(1);
            });
            assertThat(calls).hasValue(1);
        } finally {
            release.countDown();
            onEdt(() -> {
                if (tableRef.get() != null) {
                    tableRef.get().cancelInspections();
                }
            });
        }
    }

    /**
     * Verifies that the table model hands exactly the effective mixin list from the approval entry to the inspector.
     */
    @Test
    public void shouldInspectExactlyEffectiveMixins() {
        var received = new AtomicReference<List<String>>();
        var entry = new ZomboidApprovalEntry("mod", "plugin", "Author", "Plugin", "mod", "Mod", "",
                directory.resolve("effective.jar"), "c".repeat(64), 0L, 0L, "",
                List.of("test.mixin.EffectiveMixin"));
        var model = new ApprovalTableModel(List.of(entry), new ApprovalMessages(), (path, mixins) -> {
            received.set(mixins);
            return new MixinTargetInspector.Result(mixins, List.of("example.Target"), List.of());
        });

        MixinTargetInspector.Result result = model.inspection(0);

        assertThat(received.get()).containsExactly("test.mixin.EffectiveMixin");
        assertThat(result.mixinClasses()).containsExactly("test.mixin.EffectiveMixin");
    }

    /**
     * Verifies that the author tooltip shows the sanitized mod ID while the entry keeps its identity value.
     *
     * @throws Exception if the EDT cannot execute the test
     */
    @Test
    public void shouldRenderSanitizedModIdInTooltip() throws Exception {
        String rawModId = "mod\u0000\r\nID\u001B\u202E";
        var messages = new ApprovalMessages();
        var entry = new ZomboidApprovalEntry(rawModId, "plugin", "Author", "Plugin", "mod", "Mod", "",
                directory.resolve("tooltip.jar"), "a".repeat(64), 0L, 0L, "", List.of());
        var model = new ApprovalTableModel(List.of(entry), messages,
                (path, mixins) -> new MixinTargetInspector.Result(mixins, List.of(), List.of()));

        onEdt(() -> {
            var table = new ApprovalTable(model, messages);
            try {
                table.setRowHeight(ApprovalTableModel.BASE_ROW_HEIGHT);
                table.setBounds(0, 0, 1200, 200);
                table.doLayout();
                var cell = table.getCellRect(0, ApprovalTableModel.AUTHOR, true);
                String tooltip = table.getToolTipText(new MouseEvent(
                        table,
                        MouseEvent.MOUSE_MOVED,
                        System.currentTimeMillis(),
                        0,
                        cell.x + 2,
                        cell.y + 2,
                        0,
                        false
                ));

                assertThat(tooltip).isNotNull().contains("mod ID");
                assertThat(tooltip).doesNotContain("\u0000", "\r", "\u001B", "\u202E");
                assertThat(entry.modId()).isEqualTo(rawModId);
            } finally {
                table.cancelInspections();
            }
        });
    }

    private ZomboidApprovalEntry entry(String hash) {
        return new ZomboidApprovalEntry("mod", "plugin", "Author", "Plugin", "mod", "Mod", "",
                directory.resolve(hash + ".jar"), hash.repeat(64), 0L, 0L, "", List.of("example.Mixin"));
    }
}
