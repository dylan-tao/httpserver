/*
 * Copyright (c) 2019, 2021, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

/*
 *          AbstractBasicAuthenticator constructor
 */


import com.beeico.bixi.api.AbstractBasicAuthenticator;
import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;


public class BasicAuthenticatorExceptionCheck {
    static final Class<NullPointerException> NPE = NullPointerException.class;
    static final Class<IllegalArgumentException> IAE = IllegalArgumentException.class;

    static AbstractBasicAuthenticator createBasicAuthenticator(String realm, Charset charset) {
        return new AbstractBasicAuthenticator(realm, charset) {
            public boolean checkCredentials(String username, String pw) {
                return true;
            }
        };
    }
    static AbstractBasicAuthenticator createBasicAuthenticator(String realm) {
        return new AbstractBasicAuthenticator(realm) {
            public boolean checkCredentials(String username, String pw) {
                return true;
            }
        };
    }

    @Test
    public void testAuthenticationException() {

        Throwable ex = assertThrows(NPE, () ->
                createBasicAuthenticator("/test", null));
        System.out.println("Valid realm and Null charset provided - " +
                "NullPointerException thrown as expected: " + ex);

        ex = assertThrows(NPE, () ->
                createBasicAuthenticator(null, UTF_8));
        System.out.println("Null realm and valid charset provided - " +
                "NullPointerException thrown as expected: " + ex);

        ex = assertThrows(IAE, () ->
                createBasicAuthenticator("", UTF_8));
        assertEquals(ex.getMessage(), "realm must not be empty");
        System.out.println("Empty string for realm and valid charset provided - " +
                "IllegalArgumentException thrown as expected: " + ex);

        ex = assertThrows(NPE, () ->
                createBasicAuthenticator(null));
        System.out.println("Null realm provided - " +
                "NullPointerException thrown as expected: " + ex);

        ex = assertThrows(IAE, () ->
                createBasicAuthenticator(""));
        assertEquals(ex.getMessage(), "realm must not be empty");
        System.out.println("Empty string for realm provided - " +
                "IllegalArgumentException thrown as expected: " + ex);

        ex = assertThrows(IAE, () ->
                createBasicAuthenticator("\"/test\""));
        assertEquals(ex.getMessage(), "realm invalid: \"/test\"");
        System.out.println("Invalid string for realm provided - " +
                "IllegalArgumentException thrown as expected: " + ex);

        ex = assertThrows(IAE, () ->
                createBasicAuthenticator("\""));
        assertEquals(ex.getMessage(), "realm invalid: \"");
        System.out.println("Invalid string for realm provided - " +
                "IllegalArgumentException thrown as expected: " + ex);

        createBasicAuthenticator("\\\"/test\\\"");
    }
}
