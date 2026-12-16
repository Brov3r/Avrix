package com.avrix.provider.zomboid.approval.ui;

import com.avrix.provider.zomboid.approval.ApprovalMessage;
import com.avrix.provider.zomboid.approval.ApprovalMessages;
import com.avrix.provider.zomboid.approval.MixinTargetInspector;
import com.avrix.provider.zomboid.approval.ZomboidApprovalDecision;
import com.avrix.provider.zomboid.approval.ZomboidApprovalEntry;
import com.avrix.provider.zomboid.approval.ApprovalLimits;
import com.avrix.utils.DisplayText;
import com.avrix.utils.FatalErrors;

import javax.swing.table.AbstractTableModel;
import java.util.ArrayList;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

/**
 * Table model backed by the pending approval entries.
 */
final class ApprovalTableModel extends AbstractTableModel {

    private static final ApprovalMessage[] COLUMN_KEYS = {
            ApprovalMessage.COLUMN_STATE,
            ApprovalMessage.COLUMN_MOD,
            ApprovalMessage.COLUMN_AUTHOR,
            ApprovalMessage.COLUMN_SIZE
    };

    /**
     * State column index.
     */
    static final int STATE = 0;

    /**
     * Mod name column index.
     */
    static final int MOD = 1;

    /**
     * Author column index.
     */
    static final int AUTHOR = 2;

    /**
     * Size column index.
     */
    static final int SIZE = 3;

    /**
     * Base table row height in pixels.
     */
    static final int BASE_ROW_HEIGHT = 34;

    /**
     * Pending approval entries.
     */
    private final List<ZomboidApprovalEntry> entries;

    /**
     * Localized messages.
     */
    private final ApprovalMessages messages;

    /**
     * Per-entry allow flags.
     */
    private final boolean[] allow;

    /**
     * Per-entry expanded flags.
     */
    private final boolean[] expanded;

    /**
     * Cached mixin inspection results keyed by entry index.
     */
    private final Map<Integer, MixinTargetInspector.Result> inspections = new ConcurrentHashMap<>();

    /**
     * Archive inspection function invoked by background workers.
     */
    private final BiFunction<Path, List<String>, MixinTargetInspector.Result> inspector;

    /**
     * Current display rows.
     */
    private List<DisplayRow> rows;

    /**
     * Creates a table model for the pending entries.
     *
     * @param entries  pending approval entries
     * @param messages localized messages
     */
    ApprovalTableModel(List<ZomboidApprovalEntry> entries, ApprovalMessages messages) {
        this(entries, messages, MixinTargetInspector::inspect);
    }

    /**
     * Creates a model with an explicit archive inspector.
     *
     * @param entries pending approval entries
     * @param messages localized messages
     * @param inspector archive inspection function, invoked by background inspection workers
     * @throws NullPointerException if any dependency or entry is null
     */
    ApprovalTableModel(List<ZomboidApprovalEntry> entries, ApprovalMessages messages,
            BiFunction<Path, List<String>, MixinTargetInspector.Result> inspector) {
        this.entries = List.copyOf(entries);
        this.messages = Objects.requireNonNull(messages, "Messages cannot be null");
        this.inspector = Objects.requireNonNull(inspector, "Inspector cannot be null");
        this.allow = new boolean[entries.size()];
        this.expanded = new boolean[entries.size()];
        this.rows = buildRows();
    }

    /**
     * Returns the number of display rows, including expanded detail rows.
     *
     * @return display row count
     */
    @Override
    public int getRowCount() {
        return rows.size();
    }

    /**
     * Returns the number of table columns.
     *
     * @return column count
     */
    @Override
    public int getColumnCount() {
        return COLUMN_KEYS.length;
    }

    /**
     * Returns the localized column name.
     *
     * @param column column index
     * @return localized column name
     */
    @Override
    public String getColumnName(int column) {
        return messages.get(COLUMN_KEYS[column]);
    }

    /**
     * Returns the value class for a column.
     *
     * @param columnIndex column index
     * @return column value class
     */
    @Override
    public Class<?> getColumnClass(int columnIndex) {
        return columnIndex == ApprovalTableModel.MOD ? Object.class : String.class;
    }

    /**
     * Returns the display value for one cell.
     *
     * @param rowIndex    display row index
     * @param columnIndex column index
     * @return cell value
     */
    @Override
    public Object getValueAt(int rowIndex, int columnIndex) {
        DisplayRow row = rows.get(rowIndex);
        if (row.detail()) {
            return columnIndex == ApprovalTableModel.MOD ? row : "";
        }

        int entryIndex = row.entryIndex();
        ZomboidApprovalEntry entry = entries.get(entryIndex);
        return switch (columnIndex) {
            case ApprovalTableModel.STATE -> entry.previousSha256().isBlank() ? "NEW" : "CHANGED";
            case ApprovalTableModel.MOD -> entry.displayName().isBlank() ? entry.pluginId() : entry.displayName();
            case ApprovalTableModel.AUTHOR -> DisplayText.blankToDash(entry.modAuthor());
            case ApprovalTableModel.SIZE -> DisplayText.formatSize(entry.size());
            default -> "";
        };
    }

    /**
     * Applies one allow value to every entry.
     *
     * @param value allow value
     */
    void setAll(boolean value) {
        for (int index = 0; index < allow.length; index++) {
            allow[index] = value;
        }
        if (getRowCount() > 0) {
            fireTableRowsUpdated(0, getRowCount() - 1);
        }
    }

    /**
     * Returns the number of approval entries.
     *
     * @return entry count
     */
    int entryCount() {
        return entries.size();
    }

    /**
     * Returns the number of allowed entries.
     *
     * @return allowed entry count
     */
    int allowedCount() {
        int count = 0;
        for (boolean value : allow) {
            if (value) {
                count++;
            }
        }
        return count;
    }

    /**
     * Returns whether an entry is allowed.
     *
     * @param entryIndex entry index
     * @return {@code true} when allowed
     */
    boolean isAllowed(int entryIndex) {
        return allow[entryIndex];
    }

    /**
     * Toggles the allow state of one entry.
     *
     * @param entryIndex entry index
     */
    void toggleAllowed(int entryIndex) {
        allow[entryIndex] = !allow[entryIndex];
    }

    /**
     * Toggles the expanded state of one display row.
     *
     * @param rowIndex display row index
     */
    void toggleExpanded(int rowIndex) {
        DisplayRow row = rows.get(rowIndex);
        if (row.detail()) {
            return;
        }
        expanded[row.entryIndex()] = !expanded[row.entryIndex()];
        rows = buildRows();
        fireTableDataChanged();
    }

    /**
     * Returns whether an entry is expanded.
     *
     * @param entryIndex entry index
     * @return {@code true} when expanded
     */
    boolean isExpanded(int entryIndex) {
        return expanded[entryIndex];
    }

    /**
     * Returns whether a display row is a detail row.
     *
     * @param rowIndex display row index
     * @return {@code true} for a detail row
     */
    boolean isDetailRow(int rowIndex) {
        return rows.get(rowIndex).detail();
    }

    /**
     * Returns the entry index for a display row.
     *
     * @param rowIndex display row index
     * @return entry index
     */
    int entryIndex(int rowIndex) {
        return rows.get(rowIndex).entryIndex();
    }

    /**
     * Returns the inspected mixin data for an entry, reading the archive on the calling thread when not cached.
     * <p>
     * UI callers should use {@link #cachedInspection(int)} and arrange inspection on a background worker.
     *
     * @param entryIndex entry index
     * @return inspection result
     */
    MixinTargetInspector.Result inspection(int entryIndex) {
        return inspections.computeIfAbsent(entryIndex, index -> {
            ZomboidApprovalEntry entry = entries.get(index);
            try {
                return Objects.requireNonNull(
                        inspector.apply(entry.jarPath(), entry.mixinClasses()),
                        "Inspection result"
                );
            } catch (Throwable failure) {
                FatalErrors.rethrowIfFatal(failure);
                return new MixinTargetInspector.Result(entry.mixinClasses(), List.of(),
                        List.of("Cannot inspect archive: " + ApprovalLimits.displayText(failure.toString())));
            }
        });
    }

    /**
     * Returns an already completed inspection without opening the archive or waiting for a worker.
     *
     * @param entryIndex entry index
     * @return completed inspection, or empty while no result is available
     */
    Optional<MixinTargetInspector.Result> cachedInspection(int entryIndex) {
        return Optional.ofNullable(inspections.get(entryIndex));
    }

    /**
     * Returns the decisions collected from the model.
     *
     * @return approval decisions
     */
    List<ZomboidApprovalDecision> decisions() {
        List<ZomboidApprovalDecision> decisions = new ArrayList<>(entries.size());
        for (int index = 0; index < entries.size(); index++) {
            decisions.add(new ZomboidApprovalDecision(entries.get(index).sha256(), allow[index]));
        }
        return decisions;
    }

    /**
     * Returns the entry at the given index.
     *
     * @param entryIndex entry index
     * @return approval entry
     */
    ZomboidApprovalEntry entryAt(int entryIndex) {
        return entries.get(entryIndex);
    }

    private List<DisplayRow> buildRows() {
        List<DisplayRow> result = new ArrayList<>(entries.size());
        for (int index = 0; index < entries.size(); index++) {
            result.add(new DisplayRow(index, false));
            if (expanded[index]) {
                result.add(new DisplayRow(index, true));
            }
        }
        return result;
    }

    private record DisplayRow(int entryIndex, boolean detail) {
    }
}
