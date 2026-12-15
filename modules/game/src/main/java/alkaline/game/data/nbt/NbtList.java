package alkaline.game.data.nbt;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * An ordered list whose elements share one tag type, fixed by the first element added (or by the file it was read
 * from, which can declare a type for an empty list). Indexed reads out of range, or of another type, read as an
 * empty value.
 */
public final class NbtList implements Nbt {
    private final List<Nbt> elements;
    private byte elementType;

    public NbtList() {
        elements = new ArrayList<>();
    }

    /** An empty list of a declared type and capacity, as read from a file. */
    NbtList(byte elementType, int capacity) {
        this.elementType = elementType;
        elements = new ArrayList<>(capacity);
    }

    @Override
    public byte type() {
        return LIST;
    }

    /** The tag id every element has; {@link #END} for a list that never had a type. */
    public byte elementType() {
        return elementType;
    }

    public int size() {
        return elements.size();
    }

    public boolean isEmpty() {
        return elements.isEmpty();
    }

    /** Appends {@code value}, which must have the list's element type (any type, while the list has none). */
    public void add(Nbt value) {
        Objects.requireNonNull(value, "value");
        if (elementType == END) {
            elementType = value.type();
        } else if (value.type() != elementType) {
            throw new IllegalArgumentException("A list of tag type " + elementType + " cannot hold type " + value.type());
        }
        elements.add(value);
    }

    /** The element at {@code index}, or null out of range. */
    public Nbt get(int index) {
        return index >= 0 && index < elements.size() ? elements.get(index) : null;
    }

    public NbtCompound getCompound(int index) {
        return get(index) instanceof NbtCompound compound ? compound : new NbtCompound();
    }

    public double getDouble(int index) {
        return get(index) instanceof NbtNumber.OfDouble number ? number.value() : 0.0;
    }

    /** A string element's text; another element's text form; "" out of range. */
    public String getString(int index) {
        Nbt element = get(index);
        return element instanceof NbtString string ? string.value() : element == null ? "" : element.toString();
    }

    @Override
    public NbtList copy() {
        NbtList copy = new NbtList(elementType, elements.size());
        for (Nbt element : elements) {
            copy.elements.add(element.copy());
        }
        return copy;
    }

    /** The elements in order, for {@link NbtIo}. */
    List<Nbt> elements() {
        return elements;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof NbtList list && elementType == list.elementType && elements.equals(list.elements);
    }

    @Override
    public int hashCode() {
        return elementType * 31 + elements.hashCode();
    }

    @Override
    public String toString() {
        StringBuilder text = new StringBuilder("[");
        for (int index = 0; index < elements.size(); index++) {
            if (index > 0) {
                text.append(',');
            }
            text.append(index).append(':').append(elements.get(index));
        }
        return text.append(']').toString();
    }
}
