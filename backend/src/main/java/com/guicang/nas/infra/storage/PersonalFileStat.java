package com.guicang.nas.infra.storage;

/** 个人空间文件 stat 结果。 */
public record PersonalFileStat(boolean dir, long size, long mtime) {}
