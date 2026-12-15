package com.liu233.omtracker;

import android.os.SharedMemory;

interface IMimo {
    boolean open(in SharedMemory pixels);
    boolean seed(in float[] box);
    int frame(out float[] result);
    void stopTracking();
    void release();
}
