package com.fongmi.android.tv.model;

import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Task;
import com.google.common.util.concurrent.FluentFuture;
import com.google.common.util.concurrent.MoreExecutors;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

final class ViewModelSearchRunner {

    private final List<Future<?>> futures;
    private final AtomicInteger epoch;

    ViewModelSearchRunner() {
        futures = new CopyOnWriteArrayList<>();
        epoch = new AtomicInteger(0);
    }

    void start(List<Site> sites, Function<Site, Callable<Result>> taskFactory, Consumer<Result> onResult) {
        int current = nextEpoch();
        cancelFutures();
        // 取消上一轮搜索的网络请求：关 socket 让卡在读取的线程立刻释放，只动带旧标记的请求
        OkHttp.cancel(tag(current - 1));
        sites.forEach(site -> execute(taskFactory.apply(site), current, onResult));
    }

    void stop() {
        int current = nextEpoch();
        cancelFutures();
        OkHttp.cancel(tag(current - 1));
    }

    private static String tag(int epoch) {
        return "search-" + epoch;
    }

    private int nextEpoch() {
        return epoch.incrementAndGet();
    }

    private void cancelFutures() {
        futures.forEach(future -> future.cancel(true));
        futures.clear();
    }

    private void execute(Callable<Result> callable, int current, Consumer<Result> onResult) {
        // 不再给聚合搜索加整体超时：原 30 秒从排队起算，慢采集源占满线程时，后排的 py 源还没执行就被取消；
        // 各站点自身的网络请求仍有各自的超时，不会无限挂住
        FluentFuture<Result> future = FluentFuture.from(Task.largeExecutor().submit(() -> {
            OkHttp.setCallTag(tag(current));
            try {
                return callable.call();
            } finally {
                OkHttp.setCallTag(null);
            }
        }));
        futures.add(future);
        future.addCallback(Task.callback(
                result -> {
                    if (epoch.get() == current) onResult.accept(result);
                }
        ), MoreExecutors.directExecutor());
    }
}
