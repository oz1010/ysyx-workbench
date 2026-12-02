package pipeline_manual

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls
import config.AutoConfig._
import config.ManuConfig._

/** EXU：ALU、分支解析与静态预测修正、CSR 读（返回旧值）、异常检测及 RAW 等待。 */
class Exu() extends Module {
  val io = IO(new Bundle {
    val in        = Flipped(Decoupled(new IdBundle()))
    val out       = Decoupled(new ExBundle())
    val gprRs1    = Input(UInt(CONFIG_DATA_WIDTH.W))
    val gprRs2    = Input(UInt(CONFIG_DATA_WIDTH.W))
    val exRead    = Output(Bool())
    val loadStall = Input(Bool()) // 相关源寄存器的结果尚未写回
    // CSR读口（读旧值）
    val csrRead   = new RegReadIO(CSR_ADDR_W, CONFIG_ADDR_WIDTH)
    // 预测失败 / 跳转修正重定向
    val redirect  = Output(new Redirect())           // 预测修正/跳转（→ IFU）
  })

  val in   = io.in.bits
  val v    = io.in.valid
  val expt = Wire(new Expt)
  ExptDefaults(expt);

  def readOperand(regAddr: UInt, regVal: UInt): UInt =
    Mux(regAddr === 0.U, 0.U, regVal)

  // EX 暂停时 ID 不会接受新指令，复用其 GPR 读口读取当前 EX 操作数。
  val operandsHeld = RegInit(false.B)
  val holdOperands = io.in.valid && !io.in.ready
  val rs1f         = readOperand(in.rs1Addr, Mux(operandsHeld, io.gprRs1, in.rs1Val))
  val rs2f         = readOperand(in.rs2Addr, Mux(operandsHeld, io.gprRs2, in.rs2Val))
  operandsHeld := holdOperands
  io.exRead    := operandsHeld || holdOperands

  // ---------------- ALU ----------------
  val isLui      = in.isLui
  val opA        = Mux(in.ctrl.isUsePc, in.pc, Mux(isLui, 0.U, rs1f))
  val opB        = Mux(in.ctrl.isUseImm, in.imm, rs2f)
  val shamt      = opB(4, 0)
  val shiftLeft  = in.ctrl.aluOp === AluOp.SLL
  val shiftInput = Mux(shiftLeft, Reverse(opA), opA)
  val shiftSign  = in.ctrl.aluOp === AluOp.SRA && opA(31)
  val shiftRight = (Cat(shiftSign, shiftInput).asSInt >> shamt)(31, 0)
  val shiftValue = Mux(shiftLeft, Reverse(shiftRight), shiftRight)
  val isControl = in.ctrl.isBrOp || in.ctrl.isJpOp
  val subtract = in.ctrl.aluOp === AluOp.SUB || in.ctrl.isBrOp ||
    in.ctrl.aluOp === AluOp.SLT || in.ctrl.aluOp === AluOp.SLTU
  val addSubB = Cat(subtract, opB ^ Fill(CONFIG_DATA_WIDTH, subtract))
  val addSubResult = Cat(0.U(1.W), opA) + addSubB + subtract
  val lt = Mux(opA(31) === opB(31), addSubResult(31), opA(31))
  val ltu = addSubResult(32)
  val aluResult = MuxLookup(in.ctrl.aluOp, addSubResult(31, 0))(
    Seq(
      AluOp.ADD  -> addSubResult(31, 0),
      AluOp.SUB  -> addSubResult(31, 0),
      AluOp.AND  -> (opA & opB),
      AluOp.OR   -> (opA | opB),
      AluOp.XOR  -> (opA ^ opB),
      AluOp.SLL  -> shiftValue,
      AluOp.SRL  -> shiftValue,
      AluOp.SRA  -> shiftValue,
      AluOp.SLT  -> lt,
      AluOp.SLTU -> ltu
    )
  )

  // ---------------- 分支解析 ----------------
  val eq         = rs1f === rs2f
  val brTaken    = in.ctrl.isBrOp && MuxLookup(in.ctrl.brOp, false.B)(
    Seq(
      BrOp.BEQ  -> eq,
      BrOp.BNE  -> !eq,
      BrOp.BLT  -> lt,
      BrOp.BGE  -> !lt,
      BrOp.BLTU -> ltu,
      BrOp.BGEU -> !ltu
    )
  )
  val pc4        = in.pc + 4.U
  val targetSum  = Mux(in.ctrl.isJalr, rs1f, in.pc) + in.imm
  val brTarget   = targetSum
  val jalrTarget = Cat(targetSum(31, 1), 0.U(1.W))
  // IF 统一预测不跳转，EX 修正所有实际跳转。
  val mispredict =
    (in.ctrl.isBrOp && brTaken) || in.ctrl.isJpOp
  val redirTgt   = MuxCase(
    pc4,
    Seq(
      in.ctrl.isJalr             -> jalrTarget,
      (in.ctrl.isJal || brTaken) -> brTarget
    )
  )

  // ---------------- 异常检测 ----------------
  // 取指目标非对齐（JAL/分支 taken/JALR）
  val fetchTgt = Mux(in.ctrl.isJalr, jalrTarget, brTarget)
  val fetchMis =
    (in.ctrl.isJal || in.ctrl.isJalr || brTaken) && fetchTgt(1, 0) =/= 0.U
  expt.en    := v && (in.ctrl.isIllegal || in.ctrl.isEcall || in.ctrl.isEbreak || fetchMis)
  expt.cause := PriorityMux(
    Seq(
      in.ctrl.isIllegal -> ExptCode.INST_ILLEGAL,
      in.ctrl.isEcall   -> ExptCode.INST_ECALL,
      in.ctrl.isEbreak  -> ExptCode.INST_EBREAK,
      fetchMis          -> ExptCode.FETCH_MISS
    )
  )

  // 与 cause 使用相同优先级；上游异常在输出处连同 tval 一起优先透传。
  val localTval = MuxCase(
    0.U,
    Seq(
      in.ctrl.isIllegal -> in.imm,
      in.ctrl.isEcall   -> 0.U,
      in.ctrl.isEbreak  -> in.pc,
      fetchMis          -> fetchTgt
    )
  )
  expt.tval := localTval

  // ---------------- CSR读写 ----------------
  io.csrRead.en   := true.B
  io.csrRead.addr := in.csrAddr
  val csrWdata = rs1f

  // ---------------- 流水线处理 ----------------
  // RAW 时保持 EX 指令，等生产者写回后从 GPR 读取真实结果。
  io.in.ready           := io.out.ready && !io.loadStall
  io.out.valid          := io.in.valid && !io.loadStall
  io.out.bits.pc        := in.pc
  io.out.bits.aluResult := Mux(
    in.ctrl.isCsrOp,
    csrWdata,
    Mux(in.ctrl.isJpOp, pc4, aluResult)
  )
  io.out.bits.storeData := Mux(in.ctrl.isCsrOp, in.csrAddr, rs2f)
  io.out.bits.rdAddr    := in.rdAddr
  io.out.bits.ctrl      := in.ctrl
  io.out.bits.csrRdata := Mux(
    in.expt.en,
    in.pc,
    Mux(
      expt.en,
      localTval,
      Mux(isControl, redirTgt, Mux(in.ctrl.isCsrOp, io.csrRead.data, 0.U))
    )
  )
  io.out.bits.expt      := Mux(io.in.bits.expt.en, io.in.bits.expt, expt)

  // ---------------- 重定向（异常时不重定向，交由 WBU 走 mtvec） ----------------
  // EX 接受指令时同步锁存事件和目标，下一拍仅冲刷前端，保留 EX/MEM 中的自身。
  // valid 每拍更新，反压或 RAW 等待时不发请求；寄存器隔断 flush 的组合反馈。
  val redirectFire   = io.in.fire && !in.expt.en && !expt.en && mispredict
  val redirectValid  = RegInit(false.B)
  val redirectTarget = Reg(UInt(CONFIG_ADDR_WIDTH.W))
  redirectValid := redirectFire
  when(redirectFire) {
    redirectTarget := redirTgt
  }
  io.redirect.valid  := redirectValid
  io.redirect.target := redirectTarget
}
