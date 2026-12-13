// Copyright 2018 The Chromium Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.
//
// Vendored from Chromium M159
// ui/android/java/src/org/chromium/ui/modelutil/PropertyModel.java.
// The subset below keeps the upstream semantics the extensions menu uses:
// key validation, UNSET defaults (0 / false / null), equality-guarded set()
// notifications, and the Builder API. AndroidX ArrayMap and the assert-only
// platform helpers were replaced by LinkedHashMap and plain Java.

package org.cem.loader.ui.modelutil;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** A model containing a set of properties, each associated with a {@link PropertyKey}. */
public class PropertyModel extends PropertyObservable<PropertyKey> {
    /** A {@link PropertyKey} that refers to a boolean value. */
    public static class ReadableBooleanPropertyKey implements PropertyKey {
        private final String mName;

        public ReadableBooleanPropertyKey() {
            this(null);
        }

        public ReadableBooleanPropertyKey(String name) {
            mName = name;
        }

        @Override
        public String toString() {
            return mName == null ? super.toString() : mName;
        }
    }

    /** A {@link PropertyKey} that refers to an integer value. */
    public static class ReadableIntPropertyKey implements PropertyKey {
        private final String mName;

        public ReadableIntPropertyKey() {
            this(null);
        }

        public ReadableIntPropertyKey(String name) {
            mName = name;
        }

        @Override
        public String toString() {
            return mName == null ? super.toString() : mName;
        }
    }

    /** A {@link PropertyKey} that refers to an integer constrained by an IntDef annotation. */
    public static class ReadableIntDefPropertyKey<T> extends ReadableIntPropertyKey {
        public ReadableIntDefPropertyKey(int defaultValue) {
            super(null);
        }

        public ReadableIntDefPropertyKey(int defaultValue, String name) {
            super(name);
        }

        /** The value returned when the model has not set this key. */
        public int getDefaultValue() {
            return 0;
        }
    }

    /** A {@link PropertyKey} that refers to a mutable object value. */
    public static class ReadableObjectPropertyKey<T> implements PropertyKey {
        private final String mName;
        private final boolean mSkipEquality;

        public ReadableObjectPropertyKey() {
            this(false, null);
        }

        public ReadableObjectPropertyKey(boolean skipEquality) {
            this(skipEquality, null);
        }

        public ReadableObjectPropertyKey(String name) {
            this(false, name);
        }

        public ReadableObjectPropertyKey(boolean skipEquality, String name) {
            mSkipEquality = skipEquality;
            mName = name;
        }

        public boolean skipEquality() {
            return mSkipEquality;
        }

        @Override
        public String toString() {
            return mName == null ? super.toString() : mName;
        }
    }

    /** A writable boolean property key. */
    public static final class WritableBooleanPropertyKey extends ReadableBooleanPropertyKey {
        public WritableBooleanPropertyKey() {
            super();
        }

        public WritableBooleanPropertyKey(String name) {
            super(name);
        }
    }

    /** A writable int property key. */
    public static final class WritableIntPropertyKey extends ReadableIntPropertyKey {
        public WritableIntPropertyKey() {
            super();
        }

        public WritableIntPropertyKey(String name) {
            super(name);
        }
    }

    /** A writable IntDef property key. */
    public static final class WritableIntDefPropertyKey<T>
            extends ReadableIntDefPropertyKey<T> {
        private final int mDefaultValue;

        public WritableIntDefPropertyKey(int defaultValue) {
            this(defaultValue, null);
        }

        public WritableIntDefPropertyKey(int defaultValue, String name) {
            super(defaultValue, name);
            mDefaultValue = defaultValue;
        }

        @Override
        public int getDefaultValue() {
            return mDefaultValue;
        }
    }

    /** A writable object property key. */
    public static final class WritableObjectPropertyKey<T>
            extends ReadableObjectPropertyKey<T> {
        public WritableObjectPropertyKey() {
            super();
        }

        public WritableObjectPropertyKey(boolean skipEquality) {
            super(skipEquality);
        }

        public WritableObjectPropertyKey(String name) {
            super(name);
        }

        public WritableObjectPropertyKey(boolean skipEquality, String name) {
            super(skipEquality, name);
        }
    }

    private static final Object UNSET = new Object();

    private final Map<PropertyKey, Object> mData;

    /** Constructs a model for the given list of keys. */
    public PropertyModel(PropertyKey... keys) {
        this(Arrays.asList(keys));
    }

    /** Constructs a model for the given collection of keys. */
    public PropertyModel(Collection<PropertyKey> keys) {
        mData = buildData(keys);
    }

    /** Returns whether the given key is contained in the property model. */
    public boolean containsKey(PropertyKey key) {
        return mData.containsKey(key);
    }

    private boolean hasValue(PropertyKey key) {
        return mData.containsKey(key) && mData.get(key) != UNSET;
    }

    /** Get the current value from the boolean based key. */
    public boolean get(ReadableBooleanPropertyKey key) {
        validateKey(key);
        Object value = mData.get(key);
        return value == UNSET ? false : (Boolean) value;
    }

    /** Get the current value from the int based key. */
    public int get(ReadableIntPropertyKey key) {
        validateKey(key);
        Object value = mData.get(key);
        return value == UNSET ? 0 : (Integer) value;
    }

    /** Get the current value from the IntDef based key. */
    public int get(ReadableIntDefPropertyKey<?> key) {
        validateKey(key);
        Object value = mData.get(key);
        return value == UNSET ? key.getDefaultValue() : (Integer) value;
    }

    /** Get the current value from the object based key. */
    @SuppressWarnings("unchecked")
    public <T> T get(ReadableObjectPropertyKey<T> key) {
        validateKey(key);
        Object value = mData.get(key);
        return value == UNSET ? null : (T) value;
    }

    /** Set the value for the given key. */
    public void set(WritableBooleanPropertyKey key, boolean value) {
        if (updateValue(key, value)) notifyPropertyChanged(key);
    }

    /** Set the value for the given key. */
    public void set(WritableIntPropertyKey key, int value) {
        if (updateValue(key, value)) notifyPropertyChanged(key);
    }

    /** Set the value for the given key. */
    public void set(WritableIntDefPropertyKey<?> key, int value) {
        if (updateValue(key, value)) notifyPropertyChanged(key);
    }

    /** Set the value for the given key. */
    public <T> void set(WritableObjectPropertyKey<T> key, T value) {
        if (updateValue(key, value)) notifyPropertyChanged(key);
    }

    private boolean updateValue(PropertyKey key, Object value) {
        validateKey(key);
        Object previous = mData.get(key);
        if (!(key instanceof WritableObjectPropertyKey)
                || !((WritableObjectPropertyKey<?>) key).skipEquality()) {
            if (Objects.equals(previous, value)) return false;
        }
        mData.put(key, value);
        return true;
    }

    private void validateKey(PropertyKey key) {
        if (!mData.containsKey(key)) {
            throw new IllegalArgumentException(
                    "Invalid key passed in: " + key + ". Current data is: " + mData);
        }
    }

    @Override
    public Collection<PropertyKey> getAllSetProperties() {
        Map<PropertyKey, Object> set = new LinkedHashMap<>();
        for (Map.Entry<PropertyKey, Object> entry : mData.entrySet()) {
            if (entry.getValue() != UNSET) set.put(entry.getKey(), entry.getValue());
        }
        return set.keySet();
    }

    @Override
    public Collection<PropertyKey> getAllProperties() {
        return mData.keySet();
    }

    /** Builder for a {@link PropertyModel}. */
    public static class Builder {
        private final Map<PropertyKey, Object> mData;

        public Builder(PropertyKey... keys) {
            this(Arrays.asList(keys));
        }

        public Builder(Collection<PropertyKey> keys) {
            mData = buildData(keys);
        }

        private void validateKey(PropertyKey key) {
            if (!mData.containsKey(key)) {
                throw new IllegalArgumentException("Invalid key passed in: " + key);
            }
        }

        public Builder with(ReadableBooleanPropertyKey key, boolean value) {
            validateKey(key);
            mData.put(key, value);
            return this;
        }

        public Builder with(ReadableIntPropertyKey key, int value) {
            validateKey(key);
            mData.put(key, value);
            return this;
        }

        public Builder with(ReadableIntDefPropertyKey<?> key, int value) {
            validateKey(key);
            mData.put(key, value);
            return this;
        }

        public <T> Builder with(ReadableObjectPropertyKey<T> key, T value) {
            validateKey(key);
            mData.put(key, value);
            return this;
        }

        public PropertyModel build() {
            PropertyModel model = new PropertyModel(mData.keySet());
            for (Map.Entry<PropertyKey, Object> entry : mData.entrySet()) {
                if (entry.getValue() == UNSET) continue;
                model.mData.put(entry.getKey(), entry.getValue());
            }
            return model;
        }
    }

    private static Map<PropertyKey, Object> buildData(Collection<PropertyKey> keys) {
        Map<PropertyKey, Object> data = new HashMap<>(keys.size());
        for (PropertyKey key : keys) {
            if (data.containsKey(key)) {
                throw new IllegalArgumentException("Duplicate key: " + key);
            }
            data.put(key, UNSET);
        }
        return data;
    }

    /** Merge lists of property keys. */
    public static PropertyKey[] concatKeys(PropertyKey[] k1, PropertyKey[] k2) {
        PropertyKey[] outList = new PropertyKey[k1.length + k2.length];
        System.arraycopy(k1, 0, outList, 0, k1.length);
        System.arraycopy(k2, 0, outList, k1.length, k2.length);
        return outList;
    }
}
