package com.box.js;

import java.util.concurrent.ThreadFactory;

/** Java 17 platform threads, automatically upgraded to virtual threads on Java 21+. */
final class ActivationThreads {
    private static final ThreadFactory FACTORY = factory();

    private static ThreadFactory factory() {
        try {
            Object builder = Thread.class.getMethod("ofVirtual").invoke(null);
            Class<?> builderType = Class.forName("java.lang.Thread$Builder");
            return (ThreadFactory) builderType.getMethod("factory").invoke(builder);
        } catch (NoSuchMethodException | ClassNotFoundException e) {
            return Thread::new;
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static Thread unstarted(String name, Runnable task) {
        Thread thread = FACTORY.newThread(task);
        thread.setName(name);
        thread.setDaemon(true);
        return thread;
    }
}
