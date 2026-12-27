package coursier.docker.tests

import coursier.cache.{ArchiveCache, FileCache}
import coursier.cache.TestUtil._
import coursier.docker.vm.{QemuFiles, Vm}
import coursier.util.{Artifact, Task}
import utest._

object VmSecurityTests extends TestSuite {

  // sha256 of "hello"
  private val helloSha256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"

  val tests = Tests {

    test("vmSshPortBoundToLoopback") {
      val netdev = Vm.netdevOption(2222)
      assert(netdev == "id=net00,type=user,hostfwd=tcp:127.0.0.1:2222-:22")
      // every port forward must be bound to the loopback interface
      val forwards = netdev.split(',').filter(_.startsWith("hostfwd=")).toSeq
      assert(forwards.nonEmpty)
      assert(forwards.forall(_.startsWith("hostfwd=tcp:127.0.0.1:")))
    }

    test("biosDebPkgCheckedBeforeExtraction") {
      withTmpDir { dir =>
        val deb = dir / "qemu-efi-aarch64.deb"
        os.write(deb, "not the expected package")
        val other = dir / "other"
        os.write(other, "other")
        val debUrl = deb.toNIO.toUri.toASCIIString
        val artifacts = QemuFiles.Artifacts(
          qemu = Artifact(other.toNIO.toUri.toASCIIString),
          bios = Some((
            Artifact(debUrl + "!data.tar.xz!usr/share/qemu-efi-aarch64/QEMU_EFI.fd"),
            Artifact(debUrl),
            helloSha256
          )),
          virtioRom = Artifact(other.toNIO.toUri.toASCIIString)
        )
        val archiveCache = ArchiveCache[Task](
          (dir / "arc").toIO,
          FileCache().copy(location = (dir / "cache").toIO)
        )
        val ex = assertThrows[Exception] {
          QemuFiles.default(Task.point(artifacts), archiveCache).unsafeRun()(archiveCache.cache.ec)
        }
        // the checksum check, not the extraction, must be what fails
        assert(ex.getMessage.contains("Digest mismatch"))
        assert(!os.exists(dir / "arc") || os.walk(dir / "arc").forall(os.isDir))
      }
    }
  }

}
