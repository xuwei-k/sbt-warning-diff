import scala.quoted.*

object A {
  inline def a1: Int = ${ impl }

  def impl(using q: Quotes): Expr[Int] = {
    q.reflect.report.info("macro info message")
    q.reflect.report.warning("macro warn message")
    '{ 8 }
  }
}
