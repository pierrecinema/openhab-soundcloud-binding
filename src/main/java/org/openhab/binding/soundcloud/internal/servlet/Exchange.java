package org.openhab.binding.soundcloud.internal.servlet;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/** Request and response of one HTTP call, independent of javax.servlet and jakarta.servlet. */
@NonNullByDefault
public interface Exchange {

    @Nullable
    String getParameter(String name);

    @Nullable
    String getHeader(String name);

    String getRequestURL();

    @Nullable
    String getQueryString();

    void setStatus(int status);

    void sendError(int status, String message) throws IOException;

    void setHeader(String name, String value);

    void setContentType(String type);

    void setCharacterEncoding(String encoding);

    PrintWriter getWriter() throws IOException;

    OutputStream getOutputStream() throws IOException;
}
