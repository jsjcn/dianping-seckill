package com.hmdp.utils;

public interface Ilock {

    Boolean tryLock(long timesec);

    void unlock();
}
