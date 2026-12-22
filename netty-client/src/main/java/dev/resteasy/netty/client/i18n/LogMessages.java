/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.i18n;

import java.lang.invoke.MethodHandles;

import org.jboss.logging.BasicLogger;
import org.jboss.logging.Logger;
import org.jboss.logging.annotations.LogMessage;
import org.jboss.logging.annotations.Message;
import org.jboss.logging.annotations.MessageLogger;
import org.jboss.logging.annotations.ValidIdRange;

/**
 * Log messages of the Netty client engine. Ids range from 1000 to 1999.
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
@MessageLogger(projectCode = "RESTEASY-NETTY")
@ValidIdRange(min = 1000, max = 1999)
public interface LogMessages extends BasicLogger {
    LogMessages LOGGER = Logger.getMessageLogger(MethodHandles.lookup(), LogMessages.class, "dev.resteasy.netty.client");

    @LogMessage(level = Logger.Level.WARN)
    @Message(id = 1000, value = "Invalid value \"%s\" for the client property %s. The default %s is used.")
    void invalidPropertyValue(Object value, String name, Object defaultValue);
}
