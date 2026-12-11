/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.replikativ.zstd;

/**
 * Little-endian heap-array access compatible with Android API 24.
 * Adapted from zstd-java 0.1.16 Memory.java under Apache-2.0.
 */
final class Memory {
    static final Memory MEMORY = new Memory();
    static final int ARRAY_BYTE_BASE_OFFSET = 0;

    private Memory() {}

    byte getByte(Object base, long address) {
        return ((byte[]) base)[(int) address];
    }

    void putByte(Object base, long address, byte value) {
        ((byte[]) base)[(int) address] = value;
    }

    short getShort(Object base, long address) {
        byte[] bytes = (byte[]) base;
        int index = (int) address;
        return (short) ((bytes[index] & 0xff) | (bytes[index + 1] << 8));
    }

    void putShort(Object base, long address, short value) {
        byte[] bytes = (byte[]) base;
        int index = (int) address;
        bytes[index] = (byte) value;
        bytes[index + 1] = (byte) (value >>> 8);
    }

    int getInt(Object base, long address) {
        byte[] bytes = (byte[]) base;
        int index = (int) address;
        return (bytes[index] & 0xff)
                | ((bytes[index + 1] & 0xff) << 8)
                | ((bytes[index + 2] & 0xff) << 16)
                | (bytes[index + 3] << 24);
    }

    void putInt(Object base, long address, int value) {
        byte[] bytes = (byte[]) base;
        int index = (int) address;
        bytes[index] = (byte) value;
        bytes[index + 1] = (byte) (value >>> 8);
        bytes[index + 2] = (byte) (value >>> 16);
        bytes[index + 3] = (byte) (value >>> 24);
    }

    long getLong(Object base, long address) {
        return (getInt(base, address) & 0xffffffffL) | ((long) getInt(base, address + 4) << 32);
    }

    void putLong(Object base, long address, long value) {
        putInt(base, address, (int) value);
        putInt(base, address + 4, (int) (value >>> 32));
    }

    static long getLong(byte[] base, long address) {
        return MEMORY.getLong((Object) base, address);
    }

    void copyMemory(Object source, long sourceAddress, Object target, long targetAddress, long size) {
        System.arraycopy((byte[]) source, (int) sourceAddress, (byte[]) target, (int) targetAddress, (int) size);
    }
}
