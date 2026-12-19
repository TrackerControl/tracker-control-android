package eu.faircode.netguard;

import android.content.Context;

public final class AutofillFailure {
    private AutofillFailure() {
    }

    public static boolean matches(String name, NullPointerException ex) {
        StackTraceElement[] stack = ex.getStackTrace();
        return Context.AUTOFILL_SERVICE.equals(name)
                && "FileDescriptor must not be null".equals(ex.getMessage())
                && stack.length > 0
                && "android.os.ParcelFileDescriptor".equals(stack[0].getClassName())
                && "<init>".equals(stack[0].getMethodName());
    }
}
