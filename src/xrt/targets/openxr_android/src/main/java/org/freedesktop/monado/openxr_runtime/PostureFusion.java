// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.util.Log;

/**
 * 手柄 6DoF 姿态融合，按官方 PostureFusion::Fusion 的状态机与增益结构重写。
 *
 * 官方实现（libruntime_service_module.so @ 0xf6b88）实测行为：
 *  - 每只手一个三态机：0 未锁定 / 2 锁定 / 0xFF 失效（this+0x60）；
 *  - 官方只在 HandSDK 6DoF state==2（PnP 光学锁定）时锁定，锁定与失锁都是瞬时的；
 *    本设备实测 state==2 与 state==1（SDK 自己的视觉惯性预测）在快速运动时每
 *    10-20 ms 交替一次，state==1 的姿态与下一次 state==2 相差仅约 3 度，因此调用方
 *    把 1 和 2 都作为有效 6DoF 姿态传入，只有 255/过期样本才算失效；
 *  - 锁定瞬间记录 6DoF 与 3DoF 的欧拉角偏移（this+0x68/0x6c/0x70），
 *    并各存一份四元数（this+0x20 = 6DoF，this+0x40 = 3DoF）；
 *  - 有效时输出 = 6DoF 欧拉角 + qGain*(3DoF 欧拉角+偏移 - 6DoF 欧拉角)，
 *    qGain（this+0x88）初始 0.98、每帧乘 0.9 衰减，约 0.3 s 内收敛到纯光学姿态；
 *  - 失锁时用存储的四元数重算偏移，增益（this+0x80）0.8 每帧乘 0.8 衰减到 0，
 *    并把状态置为 0xFF（官方随即不再上报该手柄位姿）。
 *
 * 本移植保留官方的状态机、增益与时序，但把欧拉角域混合换算成四元数域 slerp，
 * 避免欧拉角万向节奇异与 ±180° 跳变，并针对本设备实测的 HandSDK 异常做保护：
 *  - 重力一致性检查对所有光学帧生效（含首次锁定/重锁）：6DoF 与 3DoF 的差必须
 *    是绕竖直轴的偏航，倾角超限说明 PnP 环被翻转，直接拒绝且永不重锚；
 *  - 与 IMU 预测相差超过 90 度的光学帧按跳变拒绝，被拒期间输出跟随 IMU 预测
 *    （anchor*3DoF）而不是冻结；只有连续 3 帧且持续 1 s 都指向同一新姿态的纯
 *    偏航跳变才重锚，短暂翻转（实测约 0.8-1 s）会等来光学自行恢复；
 *  - 静止（HID IMU 判定）期间忽略光学抖动，进入静止瞬间以当前输出重捕锚点，
 *    输出从当前姿态沿 IMU 增量平滑保持，并把 qGain 复位到 0.98，使恢复运动时
 *    从当前姿态平滑收敛到光学姿态而不是跟着抖动跳变；
 *  - 失锁增益衰减到 0 后冻结在最后一次光学姿态而不是交给会漂移的 3DoF，
 *    避免丢失后原地打转。
 * 坐标变换、手柄模型矫正与既有校准都不受影响，输出仍与 GetSixDofPosture
 * 同处 HMD 世界坐标系。
 */
final class PostureFusion {
    private static final String EVENT_TAG = "Cv10HandEvent";
    private static final long REJECT_LOG_INTERVAL_NS = 500_000_000L;
    private static final int LOST = 0xFF;
    // 官方每帧增益衰减按 72 Hz 折算，保证不同帧率下的时间常数一致。
    private static final double NOMINAL_HZ = 72.0;
    // 锁定瞬间 6DoF 与 3DoF 的姿态差应当是纯偏航；超过该倾角说明 PnP 环被翻转。
    private static final double MAX_CORRECTION_TILT = Math.toRadians(22.0);
    // 光学帧与 IMU 预测相差过大时按环翻转处理，丢弃该帧而不是硬切。
    private static final double MAX_OPTICAL_JUMP = Math.toRadians(90.0);
    // 连续多帧且持续一段时间都指向同一新姿态时才视为真实重定位，避免把瞬时抖动重锚。
    private static final double REANCHOR_CLOSE = Math.toRadians(15.0);
    private static final int REANCHOR_CONFIRM_COUNT = 3;
    private static final long REANCHOR_CONFIRM_NS = 1_000_000_000L;
    // 静止期间向 IMU 预测收敛、被拒期间向预测收敛的时间常数。
    private static final double PREDICT_TAU_SECONDS = 0.08;
    private static final double[] IDENTITY = {0, 0, 0, 1};

    private static final class Hand {
        // 0 未锁定 / 2 锁定 / 0xFF 失效，与官方状态字段一致。
        int state = 0;
        // 3DoF 世界系到 6DoF（光学）世界系的旋转，锁定瞬间捕获。
        double[] anchor = {0, 0, 0, 1};
        double[] lastOpticalQ = {0, 0, 0, 1};
        double[] lastImuQ = {0, 0, 0, 1};
        double[] outQ = {0, 0, 0, 1};
        // 官方 this+0x88：IMU 分量权重，锁定/重锁时置 0.98，有效期每帧乘 0.9。
        double qGain = 0.98;
        // 官方 this+0x80：失效期权重，0.8 每帧乘 0.8，低于 0.01 归零。
        double lossGain = 0.8;
        long lastFusionNs;
        // 连续被拒的光学帧，用于识别持续存在的新姿态（如世界系偏航重置）。
        double[] pendingQ;
        int pendingCount;
        long pendingSinceNs;
        long lastRejectLogNs;
        String lastRejectReason = "";
        // 是否处于静止分支；进入静止的第一帧用当前输出重捕锚点。
        boolean wasStill;
    }

    private final Hand[] hands = {new Hand(), new Hand()};

    private static double[] normalize(double[] q) {
        double n = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (n < 1e-9) return new double[] {0, 0, 0, 1};
        return new double[] {q[0] / n, q[1] / n, q[2] / n, q[3] / n};
    }

    private static double[] mul(double[] a, double[] b) {
        double ax = a[0], ay = a[1], az = a[2], aw = a[3];
        double bx = b[0], by = b[1], bz = b[2], bw = b[3];
        return new double[] {
                aw * bx + ax * bw + ay * bz - az * by,
                aw * by - ax * bz + ay * bw + az * bx,
                aw * bz + ax * by - ay * bx + az * bw,
                aw * bw - ax * bx - ay * by - az * bz};
    }

    private static double[] inverse(double[] q) {
        return new double[] {-q[0], -q[1], -q[2], q[3]};
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3];
    }

    private static double angleBetween(double[] a, double[] b) {
        double d = Math.min(1.0, Math.abs(dot(a, b)));
        return 2.0 * Math.acos(d);
    }

    private static String deg(double radians) {
        return String.format(java.util.Locale.US, "%.1f", Math.toDegrees(radians));
    }

    /**
     * libctrl3dof 与 HandSDK 都是 +Y 朝上的重力对齐坐标系，合法的 6DoF-3DoF
     * 姿态差应当是绕 +Y 的偏航；倾角过大说明 PnP 环被翻转（90-180 度）。
     */
    private static boolean isGravityConsistent(double[] correction) {
        double x = correction[0], y = correction[1], z = correction[2], w = correction[3];
        double cosTilt = 1.0 - 2.0 * (x * x + z * z);
        double tilt = Math.acos(Math.max(-1.0, Math.min(1.0, cosTilt)));
        return tilt <= MAX_CORRECTION_TILT;
    }

    private static double[] slerp(double[] a, double[] b, double t) {
        if (t <= 0.0) return a.clone();
        if (t >= 1.0) return b.clone();
        double d = dot(a, b);
        if (d < 0) {
            b = new double[] {-b[0], -b[1], -b[2], -b[3]};
            d = -d;
        }
        if (d > 0.9995) {
            return normalize(new double[] {
                    a[0] + t * (b[0] - a[0]),
                    a[1] + t * (b[1] - a[1]),
                    a[2] + t * (b[2] - a[2]),
                    a[3] + t * (b[3] - a[3])});
        }
        double theta = Math.acos(Math.min(1.0, Math.max(-1.0, d)));
        double sinTheta = Math.sin(theta);
        double wa = Math.sin((1.0 - t) * theta) / sinTheta;
        double wb = Math.sin(t * theta) / sinTheta;
        return normalize(new double[] {
                wa * a[0] + wb * b[0],
                wa * a[1] + wb * b[1],
                wa * a[2] + wb * b[2],
                wa * a[3] + wb * b[3]});
    }

    private static void event(int hand, String message) {
        Log.i(EVENT_TAG, (hand == 1 ? "R" : "L") + " fusion " + message);
    }

    private static void logReject(Hand h, int hand, String reason, double errRad, long nowNs) {
        if (reason.equals(h.lastRejectReason) && nowNs - h.lastRejectLogNs < REJECT_LOG_INTERVAL_NS) return;
        h.lastRejectReason = reason;
        h.lastRejectLogNs = nowNs;
        event(hand, "reject reason=" + reason + " errDeg=" + deg(errRad));
    }

    private static void clearPending(Hand h) {
        h.pendingQ = null;
        h.pendingCount = 0;
        h.pendingSinceNs = 0;
    }

    /** 沿 IMU 预测输出，并从当前 outQ 平滑过渡，避免切入预测时出现台阶。 */
    private static double[] followPredicted(Hand h, double[] imu, double dtSec) {
        double[] predicted = normalize(mul(h.anchor, imu));
        h.lastImuQ = imu.clone();
        double alpha = 1.0 - Math.exp(-dtSec / PREDICT_TAU_SECONDS);
        h.outQ = slerp(h.outQ, predicted, alpha);
        return h.outQ.clone();
    }

    /**
     * @param hand 0 = left, 1 = right
     * @param q3 3DoF IMU orientation xyzw in the HMD world frame
     * @param q6 6DoF optical orientation xyzw if valid6; ignored otherwise
     * @param valid6 true when the HandSDK pose state is 1 or 2 (fresh sample)
     * @param still HID IMU stationary flag
     * @param nowNs host monotonic time in nanoseconds
     * @return fused orientation xyzw in the same HMD world frame as q6
     */
    synchronized double[] fusion(int hand, double[] q3, double[] q6, long opticalSequence,
            boolean valid6, boolean still, long nowNs) {
        Hand h = hands[hand];
        double[] imu = q3 == null ? null : normalize(q3);
        double[] optical = valid6 && q6 != null && opticalSequence > 0 ? normalize(q6) : null;

        double dtSec = h.lastFusionNs == 0 ? 0.0 : (nowNs - h.lastFusionNs) * 1e-9;
        if (dtSec < 0.0) dtSec = 0.0;
        if (dtSec > 0.25) dtSec = 0.25;
        h.lastFusionNs = nowNs;

        // 进入静止的瞬间用当前输出重捕锚点，使静止输出从当前姿态沿 IMU 增量保持，
        // 不会切到锁定以来已漂移数度的旧预测而出现台阶。
        if (still) {
            if (!h.wasStill) {
                h.wasStill = true;
                if (imu != null && h.state == 2) {
                    h.anchor = normalize(mul(h.outQ, inverse(imu)));
                    h.qGain = 0.98;
                }
            }
        } else {
            h.wasStill = false;
        }

        // 光学帧校验：重力一致性对所有状态（含首次锁定/重锁）生效；与 IMU 预测
        // 相差超过 90 度按跳变处理。单帧异常先拒绝并沿 IMU 预测输出；只有持续 1 s
        // 的纯偏航新姿态才重锚。重力异常（PnP 环翻转）物理上不可能，永不重锚。
        boolean rejected = false;
        if (optical != null) {
            String reason = null;
            double errRad = 0.0;
            if (imu != null) {
                double[] candidate = mul(optical, inverse(imu));
                if (!isGravityConsistent(candidate)) {
                    reason = "gravity";
                    errRad = angleBetween(candidate, IDENTITY);
                } else if (h.state == 2) {
                    double[] predicted = normalize(mul(h.anchor, imu));
                    double err = angleBetween(predicted, optical);
                    if (err > MAX_OPTICAL_JUMP) {
                        reason = "jump";
                        errRad = err;
                    }
                }
            }
            if (reason != null) {
                rejected = true;
                logReject(h, hand, reason, errRad, nowNs);
                if ("jump".equals(reason)) {
                    boolean same = h.pendingQ != null
                            && angleBetween(h.pendingQ, optical) < REANCHOR_CLOSE;
                    if (!same) {
                        h.pendingSinceNs = nowNs;
                        h.pendingCount = 0;
                    }
                    h.pendingCount++;
                    h.pendingQ = optical.clone();
                    // 连续被拒的跳变帧本身指向同一新姿态时，就是稳定重定位；
                    // 与之前输出相差在 15° 以内直接切换，超出则不采用，避免把抖动帧硬跳。
                    if (h.pendingCount >= REANCHOR_CONFIRM_COUNT
                            && nowNs - h.pendingSinceNs >= REANCHOR_CONFIRM_NS) {
                        boolean close = h.pendingCount >= 3
                                && angleBetween(h.pendingQ, h.outQ) < REANCHOR_CLOSE;
                        if (close) {
                            event(hand, "reanchor reason=" + reason + " errDeg=" + deg(errRad));
                            h.anchor = imu != null
                                    ? normalize(mul(optical, inverse(imu))) : IDENTITY.clone();
                            h.qGain = 0.98;
                            h.state = 2;
                            h.lastOpticalQ = optical.clone();
                            if (imu != null) h.lastImuQ = imu.clone();
                            h.outQ = optical.clone();
                            clearPending(h);
                        } else {
                            clearPending(h);
                        }
                    }
                    optical = null;
                } else {
                    optical = null;
                }
            } else {
                clearPending(h);
            }
        }

        if (h.state == 2) {
            if (still) {
                // 静止时 HandSDK 预测姿态仍有 1-2 度抖动与偶发 10-180 度跳点，
                // 忽略光学、沿 IMU 预测平滑保持；qGain 复位，恢复运动后平滑收敛到光学。
                if (imu != null) {
                    h.qGain = 0.98;
                    return followPredicted(h, imu, dtSec);
                }
                return h.outQ.clone();
            }
            if (optical != null) {
                if (imu != null) {
                    double[] predicted = normalize(mul(h.anchor, imu));
                    // 官方有效分支：qGain 每帧乘 0.9（按 72 Hz 折算），
                    // 输出 = slerp(光学, IMU 预测, qGain)，逐步收敛到光学姿态。
                    h.qGain *= Math.pow(0.9, dtSec * NOMINAL_HZ);
                    h.lastOpticalQ = optical.clone();
                    h.lastImuQ = imu.clone();
                    h.outQ = slerp(optical, predicted, h.qGain);
                } else {
                    // 没有 3DoF 时直接采用光学姿态。
                    h.lastOpticalQ = optical.clone();
                    h.outQ = optical.clone();
                }
                return h.outQ.clone();
            }
            // 光学丢失（state==2 但 6DoF 无效/过期）：不冻结在最后光学姿态，
            // 沿 IMU 预测继续输出，避免放久后出在原地；光学恢复后按 still 与否
            // 分别平滑重锁（still）或瞬时重锁（非静止，见 test13）。
            if (imu != null) {
                h.qGain = 0.98;
                return followPredicted(h, imu, dtSec);
            }
            return h.outQ.clone();
        }

        if (h.state == LOST) {
            if (optical != null) {
                if (still && imu != null) {
                    // 静止期间的光学恢复不采用抖动光学帧，而是以当前输出重捕锚点，
                    // 从当前姿态沿 IMU 增量平滑保持。
                    h.anchor = normalize(mul(h.outQ, inverse(imu)));
                    h.state = 2;
                    h.qGain = 0.98;
                    event(hand, "relock");
                    return followPredicted(h, imu, dtSec);
                }
                // 官方重锁分支：qGain 置 0.98，重新捕获偏移并立即输出光学姿态。
                lockTo(h, optical, imu, 0.98);
                event(hand, "relock");
                return h.outQ.clone();
            }
            // 官方 0xFF 未恢复分支：lossGain 每帧乘 0.8，低于 0.01 归零。
            h.lossGain *= Math.pow(0.8, dtSec * NOMINAL_HZ);
            if (h.lossGain < 0.01) h.lossGain = 0.0;
            return lostBlend(h, imu);
        }

        // state == 0 未锁定
        if (optical != null) {
            // 官方首次锁定分支：直接输出光学姿态，记录偏移，qGain 置 0.98。
            lockTo(h, optical, imu, 0.98);
            event(hand, "optical-lock");
            return h.outQ.clone();
        }
        if (imu != null) {
            // 未锁定前用 3DoF 姿态占位，首次光学锁定后立即切到光学姿态。
            h.lastImuQ = imu.clone();
            h.outQ = imu.clone();
        }
        return h.outQ.clone();
    }

    private static void lockTo(Hand h, double[] optical, double[] imu, double qGain) {
        h.anchor = imu != null
                ? normalize(mul(optical, inverse(imu))) : new double[] {0, 0, 0, 1};
        h.qGain = qGain;
        h.state = 2;
        h.lastOpticalQ = optical.clone();
        if (imu != null) h.lastImuQ = imu.clone();
        h.outQ = optical.clone();
        clearPending(h);
    }

    /**
     * 失锁期间的输出：slerp(最后一次光学姿态, IMU 预测, lossGain)。
     * 官方在此分支把输出逐步交给 3DoF；本设备上 libctrl3dof 偏航会缓慢漂移，
     * 完全交给 3DoF 会表现为丢失后原地打转，因此 lossGain 衰减到 0 后冻结在
     * 最后一次光学姿态，等 state==2 光学恢复后瞬时重锁。
     */
    private static double[] lostBlend(Hand h, double[] imu) {
        if (imu != null) {
            double[] predicted = normalize(mul(h.anchor, imu));
            h.outQ = slerp(h.lastOpticalQ, predicted, h.lossGain);
            h.lastImuQ = imu.clone();
        }
        return h.outQ.clone();
    }

    synchronized void reset() {
        for (Hand h : hands) {
            h.state = 0;
            h.anchor = new double[] {0, 0, 0, 1};
            h.lastOpticalQ = new double[] {0, 0, 0, 1};
            h.lastImuQ = new double[] {0, 0, 0, 1};
            h.outQ = new double[] {0, 0, 0, 1};
            h.qGain = 0.98;
            h.lossGain = 0.8;
            h.lastFusionNs = 0;
            clearPending(h);
            h.lastRejectLogNs = 0;
            h.lastRejectReason = "";
            h.wasStill = false;
        }
    }
}
