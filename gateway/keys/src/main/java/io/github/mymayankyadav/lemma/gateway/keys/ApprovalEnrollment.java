package io.github.mymayankyadav.lemma.gateway.keys;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.util.UUID;

/** Persists the attempted revision before registering an approval key on its A5 device. */
final class ApprovalEnrollment {
    private static final Object LOCK = new Object();

    private final Path directory;
    private final DeviceKeyGateway devices;

    record Receipt(UUID enrollmentId, long revision) {}

    private record State(String approvalKey, long revision, boolean accepted) {}

    ApprovalEnrollment(Path directory, DeviceKeyGateway devices) {
        this.directory = directory;
        this.devices = devices;
    }

    Receipt register(DeviceKeyGateway.Registration device, String accessToken, byte[] approvalSpki,
            DeviceKeyGateway.ApprovalKeyCheck requireCurrent) throws GeneralSecurityException, IOException {
        DeviceKeyGateway.ApprovalKeyCheck current = () -> {
            devices.requireCurrentRegistration(device);
            requireCurrent.requireCurrent();
        };
        synchronized (LOCK) {
            var lockPath = directory.resolve("lemma.a18.approval.registration.lock");
            try (var channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    var lock = channel.lock()) {
                current.requireCurrent();
                String approvalKey = AppDevicePublicKey.encode(approvalSpki);
                if (device.deviceKey().equals(approvalKey)) throw new InvalidKeyException("The approval key must be separate");
                var path = directory.resolve("lemma.a18.approval." + device.accountId() + "." + device.deviceId() + ".v1");
                var stored = read(path);
                var attempt = attempt(device, accessToken, approvalKey, stored);
                try {
                    return submit(path, device, accessToken, current, stored, attempt);
                } catch (DeviceKeyGateway.StaleApprovalEnrollmentException e) {
                    current.requireCurrent();
                    var corrected = reconcile(device, accessToken, approvalKey);
                    if (corrected.revision() == attempt.revision()) throw e;
                    return submit(path, device, accessToken, current, attempt, corrected);
                }
            }
        }
    }

    private State attempt(DeviceKeyGateway.Registration device, String accessToken, String approvalKey, State stored)
            throws GeneralSecurityException, IOException {
        if (stored == null) return nextRevision(approvalKey, 0);
        if (stored.approvalKey().equals(approvalKey)) return stored;
        if (stored.accepted()) return nextRevision(approvalKey, stored.revision());
        // A transport failure can leave the old key active or leave its revision available.
        return reconcile(device, accessToken, approvalKey);
    }

    private State reconcile(DeviceKeyGateway.Registration device, String accessToken, String approvalKey)
            throws GeneralSecurityException, IOException {
        var active = devices.activeApproval(device, accessToken);
        if (active == null) return nextRevision(approvalKey, 0);
        if (active.revision() <= 0) throw new IOException("Invalid active approval enrollment revision");
        if (approvalKey.equals(active.approvalKey())) return new State(approvalKey, active.revision(), false);
        return nextRevision(approvalKey, active.revision());
    }

    private Receipt submit(Path path, DeviceKeyGateway.Registration device, String accessToken,
            DeviceKeyGateway.ApprovalKeyCheck current, State stored, State attempt)
            throws GeneralSecurityException, IOException {
        if (!attempt.equals(stored)) write(path, attempt);
        UUID id = devices.registerApprovalKey(device, accessToken, attempt.approvalKey(), attempt.revision(), current);
        if (!attempt.accepted()) write(path, new State(attempt.approvalKey(), attempt.revision(), true));
        current.requireCurrent();
        return new Receipt(id, attempt.revision());
    }

    private static State nextRevision(String approvalKey, long activeRevision) throws IOException {
        if (activeRevision == Long.MAX_VALUE) throw new IOException("Approval enrollment revisions are exhausted");
        return new State(approvalKey, activeRevision + 1, false);
    }

    private static State read(Path path) throws IOException {
        if (!Files.exists(path)) return null;
        if (Files.size(path) > 128) throw new IOException("Invalid saved approval enrollment");
        String[] values = new String(Files.readAllBytes(path), StandardCharsets.US_ASCII).split("\n", -1);
        if (values.length != 3 || !(values[2].equals("accepted") || values[2].equals("pending"))) {
            throw new IOException("Invalid saved approval enrollment");
        }
        try {
            long revision = Long.parseLong(values[1]);
            if (revision <= 0 || !Long.toString(revision).equals(values[1])) {
                throw new IOException("Invalid saved approval enrollment revision");
            }
            AppDevicePublicKey.decode(values[0]);
            return new State(values[0], revision, values[2].equals("accepted"));
        } catch (NumberFormatException | GeneralSecurityException e) {
            throw new IOException("Invalid saved approval enrollment", e);
        }
    }

    private static void write(Path path, State state) throws IOException {
        var temporary = path.resolveSibling(path.getFileName() + ".tmp");
        var contents = state.approvalKey() + "\n" + state.revision() + "\n" + (state.accepted() ? "accepted" : "pending");
        try (var output = new FileOutputStream(temporary.toFile())) {
            output.write(contents.getBytes(StandardCharsets.US_ASCII));
            output.getFD().sync();
        }
        Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
