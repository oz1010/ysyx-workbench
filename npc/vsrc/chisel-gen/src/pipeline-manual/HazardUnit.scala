package pipeline_manual

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls
import config.AutoConfig._
import config.ManuConfig._

class HazardUnit() extends Module {
  val io = IO(new Bundle {
    // EX 级等待使用的源寄存器
    val exRs1   = Input(UInt(GPR_ADDR_W.W))
    val exRs2   = Input(UInt(GPR_ADDR_W.W))
    val exValid = Input(Bool())

    val lsRd    = Input(UInt(GPR_ADDR_W.W))
    val lsWrite = Input(Bool())
    val lsValid = Input(Bool())
    val wbRd    = Input(UInt(GPR_ADDR_W.W))
    val wbWrite = Input(Bool())
    val wbValid = Input(Bool())

    val stallEx = Output(Bool()) // 保持 EX 指令，由 ready 反压上游
  })

  def raw(rd: UInt, write: Bool, valid: Bool): Bool =
    valid && write && rd =/= 0.U && (rd === io.exRs1 || rd === io.exRs2)

  io.stallEx := io.exValid &&
    (raw(io.lsRd, io.lsWrite, io.lsValid) || raw(io.wbRd, io.wbWrite, io.wbValid))
}
