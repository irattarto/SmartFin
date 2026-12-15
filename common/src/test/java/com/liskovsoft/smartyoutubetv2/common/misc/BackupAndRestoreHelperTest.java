package com.liskovsoft.smartyoutubetv2.common.misc;

import com.liskovsoft.sharedutils.helpers.FileHelpers;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

/**
 * SmartFin: a bad backup file must not cost the user the data that is there already
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class BackupAndRestoreHelperTest {
    private BackupAndRestoreHelper mHelper;
    private File mMediaDir;
    private File mZip;

    @Before
    public void setUp() throws IOException {
        mHelper = new BackupAndRestoreHelper(RuntimeEnvironment.getApplication());
        mMediaDir = FileHelpers.getExternalMediaDirectory(RuntimeEnvironment.getApplication());
        mMediaDir.mkdirs();
        mZip = new File(mMediaDir, "import.zip");
        File dataDir = new File(mMediaDir, "data");
        dataDir.mkdirs();
        write(new File(dataDir, "old.txt"), "old".getBytes());
    }

    @Test
    public void testImportReplacesData() throws IOException {
        write(mZip, zip("data/new.txt", "data/sub/two.txt"));
        mHelper.unpackTempZip(mZip);

        assertFiles("new.txt", "sub");
    }

    @Test
    public void testImportWithoutRootFolder() throws IOException {
        write(mZip, zip("new.txt", "sub/two.txt"));
        mHelper.unpackTempZip(mZip);

        assertFiles("new.txt", "sub");
    }

    @Test
    public void testBadArchivesKeepData() throws IOException {
        byte[] good = zip("data/new.txt", "data/two.txt");

        assertRejected("not a zip".getBytes());
        assertRejected(Arrays.copyOf(good, 60)); // cut in the first file
        assertRejected(zip("data/new.txt", "../../evil.txt"));
        assertRejected(zip("data/")); // nothing in it

        assertFalse(new File(mMediaDir, "../evil.txt").exists());
    }

    private void assertRejected(byte[] archive) throws IOException {
        write(mZip, archive);
        assertThrows(IllegalStateException.class, () -> mHelper.unpackTempZip(mZip));
        assertFiles("old.txt");
    }

    private void assertFiles(String... names) {
        String[] files = new File(mMediaDir, "data").list();
        Arrays.sort(files);
        assertEquals(Arrays.asList(names), Arrays.asList(files));
        assertFalse(mZip.exists());
        assertFalse(new File(mMediaDir, "data_import").exists());
        assertFalse(new File(mMediaDir, "data_old").exists());
    }

    private static byte[] zip(String... names) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(result)) {
            for (String name : names) {
                zip.putNextEntry(new ZipEntry(name));
                if (!name.endsWith("/")) {
                    zip.write("content of the file".getBytes());
                }
                zip.closeEntry();
            }
        }
        return result.toByteArray();
    }

    private static void write(File file, byte[] content) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(content);
        }
    }
}
