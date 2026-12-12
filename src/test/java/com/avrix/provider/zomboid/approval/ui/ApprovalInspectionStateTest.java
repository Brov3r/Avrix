package com.avrix.provider.zomboid.approval.ui;

import com.avrix.provider.zomboid.approval.ApprovalLanguages;
import com.avrix.provider.zomboid.approval.ApprovalMessage;
import com.avrix.provider.zomboid.approval.ApprovalMessages;
import com.avrix.provider.zomboid.approval.MixinTargetInspector;
import com.avrix.provider.zomboid.approval.ZomboidApprovalEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.avrix.provider.zomboid.approval.ui.ApprovalUiTestSupport.contents;
import static com.avrix.provider.zomboid.approval.ui.ApprovalUiTestSupport.onEdt;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies pending versus empty targets and language switching without reopening inspected archives.
 */
@Timeout(15)
class ApprovalInspectionStateTest {
    @TempDir
    private Path directory;

    @Test
    void shouldShowLoadingWithoutClaimingNoTargetsAndRefreshAfterCompletion() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var workerFailure = new AtomicReference<Throwable>();
        var messages = new ApprovalMessages(ApprovalLanguages.detect(Locale.ENGLISH));
        var model = new ApprovalTableModel(List.of(entry()), messages, (path, mixins) -> {
            calls.incrementAndGet();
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
        var table = new AtomicReference<ApprovalTable>();
        try {
            onEdt(() -> {
                table.set(new ApprovalTable(model, messages));
                model.toggleExpanded(0);
                table.get().updateRowHeights();
                var text = contents(table.get().detailPanel(0));
                assertThat(text).contains(messages.get(ApprovalMessage.DETAIL_INSPECTION_LOADING),
                        ApprovalInspectionText.get(messages, "detail.section.targets.pending"));
                assertThat(text).doesNotContain(messages.get(ApprovalMessage.DETAIL_TARGETS_EMPTY),
                        messages.format(ApprovalMessage.DETAIL_SECTION_TARGETS, 0),
                        messages.get(ApprovalMessage.DETAIL_SECTION_NOTES));
            });
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            onEdt(() -> {
                messages.setLanguage(ApprovalLanguages.detect(Locale.of("ru")));
                table.get().languageChanged();
                assertThat(contents(table.get().detailPanel(0)))
                        .contains(messages.get(ApprovalMessage.DETAIL_INSPECTION_LOADING))
                        .doesNotContain(messages.get(ApprovalMessage.DETAIL_TARGETS_EMPTY));
            });
            assertThat(calls).hasValue(1);
            release.countDown();
            var finished = new AtomicBoolean();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!finished.get() && System.nanoTime() < deadline) {
                onEdt(() -> finished.set(contents(table.get().detailPanel(0))
                        .contains(messages.format(ApprovalMessage.DETAIL_SECTION_TARGETS, 1))));
                if (!finished.get()) {
                    Thread.sleep(10L);
                }
            }
            assertThat(finished).isTrue();
            assertThat(model.cachedInspection(0).orElseThrow().targetClasses()).containsExactly("example.Target");
            assertThat(calls).hasValue(1);
            assertThat(workerFailure.get()).isNull();
        } finally {
            release.countDown();
            onEdt(() -> {
                if (table.get() != null) {
                    table.get().cancelInspections();
                }
            });
        }
    }

    @Test
    void shouldTranslateCachedFailureAndShowUnknownInsteadOfEmptyTargets() throws Exception {
        var calls = new AtomicInteger();
        var messages = new ApprovalMessages(ApprovalLanguages.detect(Locale.ENGLISH));
        var model = new ApprovalTableModel(List.of(entry()), messages, (path, mixins) -> {
            calls.incrementAndGet();
            return MixinTargetInspector.inspect(path, mixins);
        });
        var cached = model.inspection(0);
        assertThat(cached.mixinClasses()).containsExactly("example.Mixin");
        assertThat(cached.issues()).singleElement().asString().startsWith("Cannot read plugin archive: ");

        onEdt(() -> {
            var table = new ApprovalTable(model, messages);
            try {
                var english = contents(table.detailPanel(0));
                assertThat(english).contains(ApprovalInspectionText.get(messages, "detail.targets.unavailable"));
                assertThat(english).doesNotContain(messages.get(ApprovalMessage.DETAIL_TARGETS_EMPTY),
                        messages.format(ApprovalMessage.DETAIL_SECTION_TARGETS, 0));
                messages.setLanguage(ApprovalLanguages.detect(Locale.of("ru")));
                table.languageChanged();
                var russian = contents(table.detailPanel(0));
                assertThat(russian).contains(ApprovalInspectionText.get(messages, "detail.targets.unavailable"));
                assertThat(String.join(" ", russian)).contains("Не удалось прочитать архив плагина:")
                        .doesNotContain("Cannot read plugin archive:");
            } finally {
                table.cancelInspections();
            }
        });
        assertThat(calls).hasValue(1);
        assertThat(model.cachedInspection(0)).containsSame(cached);
    }

    private ZomboidApprovalEntry entry() {
        return new ZomboidApprovalEntry("mod", "plugin", "Author", "Plugin", "mod", "Mod", "",
                directory.resolve("missing.jar"), "a".repeat(64), 0L, 0L, "", List.of("example.Mixin"));
    }
}
