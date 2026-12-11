package org.researchzosho.drive.aws;

import org.junit.jupiter.api.Test;
import org.researchzosho.Config;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The suite never uses the AWS sign-in of the machine it runs on (0.8.8, librarian/build.gradle.kts): the aws command is a program that is
 * not there, the machine's own role is not asked for, and none of the developer's AWS variables reaches a test.
 */
class AwsSuiteGuardTest {

    @Test
    void theSuiteHasNoAwsSignInOfTheMachine() {
        for (String k : System.getenv().keySet()) assertTrue(!k.startsWith("AWS_") || k.equals("AWS_EC2_METADATA_DISABLED"), k + " reached the suite from the machine that runs it");
        assertEquals("true", System.getenv("AWS_EC2_METADATA_DISABLED"), "the machine's own role is not asked for");
        String cli = Config.get("RESEARCHZOSHO_AWS_CLI", "aws");
        assertEquals("researchzosho-suite-has-no-aws-command", cli);
        assertFalse(AwsCredentials.onPath(cli), "the aws command the suite is given is not there");
    }
}
