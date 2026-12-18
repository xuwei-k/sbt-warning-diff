package warning_diff

import sbt.Keys.*
import sbt.internal.inc.Analysis
import sbt.plugins.JvmPlugin
import sbt.{*, given}
import sjsonnew.BasicJsonProtocol.*
import sjsonnew.JsonFormat
import sjsonnew.Unbuilder
import warning_diff.JsonClassOps.*
import warning_diff.WarningDiffPluginCompat.*

object WarningDiffPlugin extends AutoPlugin {
  object autoImport {
    val warningsDiffFile = settingKey[File]("")
    val warningsCurrentFile = settingKey[File]("")
    val warningsPreviousFile = settingKey[File]("")
    @transient
    val warnings = taskKey[Warnings]("")
    @transient
    val warningsFilter = taskKey[Warning => Boolean]("")
    @transient
    val warningsDiff = taskKey[WarningDiff]("")
    @transient
    val warningsAll = taskKey[Warnings]("")
    @transient
    val warningsPrevious = taskKey[Option[Warnings]]("")

    @transient
    val warningsReviewdogDiagnosticFormatFile = taskKey[File]("")
    @transient
    val warningsReviewdogDiagnosticFormat = taskKey[warning_diff.rdf.DiagnosticResult](
      "https://github.com/reviewdog/reviewdog/tree/a9298ff2720c4b0/proto/rdf"
    )
  }

  import autoImport.*

  type WarningDiff = List[String]
  type Warnings = Seq[Warning]
  def loadWarningsFromJsonFile(file: File): Warnings = {
    val unbuilder = new Unbuilder(sjsonnew.support.scalajson.unsafe.Converter.facade)
    val json = sjsonnew.support.scalajson.unsafe.Parser.parseFromFile(file).get
    implicitly[JsonFormat[Warnings]].read(Option(json), unbuilder)
  }

  override def trigger = allRequirements

  override def requires: Plugins = JvmPlugin

  private[warning_diff] val warningConfigs = Seq(Compile, Test)

  // https://github.com/sbt/sbt/blob/8ead89691f9466cba698c/main/src/main/scala/sbt/Keys.scala#L640-L641
  private val sbtCompilerReporterInternalKey = TaskKey[xsbti.Reporter]("compilerReporter").withRank(KeyRanks.DTask)

  override def projectSettings: Seq[Def.Setting[?]] = warningConfigs.flatMap { x =>
    Def.settings(
      (x / warningsFilter) := { value =>
        !value.severity.contains("INFO")
      },
      (x / warnings) := Def.uncached {
        val r = (x / compile / sbtCompilerReporterInternalKey).value
        val values = (x / compile).result.value.toEither match {
          case Right(a: Analysis) =>
            a.infos.allInfos.values.flatMap(i => i.getReportedProblems ++ i.getUnreportedProblems)
          case _ =>
            r.problems().toSeq
        }
        val filter = (x / warningsFilter).value
        values.map(Warning.fromSbt).toSeq.filter(filter).distinct
      }
    )
  }

  private[this] val dir = file("target") / "warnings"

  override def buildSettings: Seq[Def.Setting[?]] = Def.settings(
    LocalRootProject / warningsCurrentFile := {
      dir / "warnings.json"
    },
    LocalRootProject / warningsDiffFile := {
      dir / "warnings.diff"
    },
    LocalRootProject / warningsPreviousFile := {
      dir / "warnings-previous.json"
    },
    LocalRootProject / warningsReviewdogDiagnosticFormatFile := {
      dir / "reviewdog.json"
    },
    LocalRootProject / warningsReviewdogDiagnosticFormat := {
      val result = rdf.DiagnosticResult.fromWarnings(
        (LocalRootProject / warningsAll).value
      )
      val f = (LocalRootProject / warningsReviewdogDiagnosticFormatFile).value
      streams.value.log.info(s"write to ${f}")
      IO.write(f, result.toJsonString + "\n")
      result
    },
    LocalRootProject / warningsPrevious := {
      val f = (LocalRootProject / warningsPreviousFile).value
      val s = streams.value
      if (f.isFile) {
        Some(loadWarningsFromJsonFile(f))
      } else {
        s.log.warn(s"$f does not exists")
        None
      }
    },
    LocalRootProject / warningsDiff := Def.taskDyn {
      (LocalRootProject / warningsPrevious).?.value.flatten match {
        case Some(previous) =>
          Def.task[WarningDiff] {
            val current = (LocalRootProject / warningsAll).value
            val order: Ordering[Warning] = Ordering.by(x => (x.position.sourcePath, x.position.line, x.message))
            def format(warnings: Warnings): Seq[String] = {
              warnings
                .sorted(using order)
                .flatMap(a => List(a.position.sourcePath.getOrElse(""), a.position.lineContent, a.message))
            }

            val result = IO.withTemporaryDirectory { dir =>
              val c = dir / "current.txt"
              val p = dir / "previous.txt"
              IO.writeLines(c, format(current))
              IO.writeLines(p, format(previous))
              sys.process
                .Process(
                  command = Seq("diff", p.getAbsolutePath, c.getAbsolutePath),
                  cwd = Some(dir)
                )
                .lineStream_!
                .toList
            }

            (LocalRootProject / warningsDiffFile).?.value match {
              case Some(diffFile) =>
                streams.value.log.info(s"write to ${diffFile}")
                IO.writeLines(diffFile, result)
              case _ =>
                streams.value.log.warn(s"${warningsDiffFile.key.label} undefined")
            }
            result
          }
        case None =>
          val s = streams.value
          Def.task[WarningDiff] {
            s.log.warn(s"empty ${warningsPrevious.key.label}")
            Nil
          }
      }
    }.value,
    LocalRootProject / warningsAll := {
      val result = Def
        .taskDyn {
          val extracted = Project.extract(state.value)
          val currentBuildUri = extracted.currentRef.build
          extracted.structure.units
            .apply(currentBuildUri)
            .defined
            .values
            .filter(
              _.autoPlugins.contains(WarningDiffPlugin)
            )
            .toList
            .flatMap { p =>
              warningConfigs.map { x =>
                LocalProject(p.id) / x / warnings
              }
            }
            .join
            .map(_.flatten)
        }
        .value
        .distinct
      (LocalRootProject / warningsCurrentFile).?.value match {
        case Some(f) =>
          streams.value.log.info(s"write to ${f}")
          IO.write(f, result.toJsonString + "\n")
        case None =>
          streams.value.log.warn(s"${warningsDiffFile.key.label} undefined")
      }
      result
    }
  )
}
