package com.mammb.fabric;

public class Index {

    private Entry[] entries;

    private Index(Entry[] entries) {
        this.entries = entries;
    }

    // value class Entry {}
    static class Entry {
        long pos;
        int byteLen;
        int chCount;
        short bufferId;
        Entry(long pos, int byteLen, int chCount, byte bufferId) {}
    }

}
