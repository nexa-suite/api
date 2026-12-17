package com.nexa.api.tenantaccessgovernance.tenantmanagement.application.service;

import com.nexa.api.tenantaccessgovernance.tenantmanagement.domain.model.TenantManagementInvariantViolation;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;

final class OrganizationLogo {
	private static final int MAX_BYTES = 65_536;
	private static final int MAX_BASE64 = 87_384;
	private static final int MAX_SIDE = 512;

	private OrganizationLogo() { }

	static String normalize(String encoded) {
		if (encoded == null) return null;
		if (encoded.length() > MAX_BASE64) throw invalid();
		try {
			byte[] bytes = Base64.getDecoder().decode(encoded);
			if (bytes.length > MAX_BYTES) throw invalid();
			try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
				var readers = ImageIO.getImageReaders(input);
				if (!readers.hasNext()) throw invalid();
				var reader = readers.next();
				try {
					if (!"png".equalsIgnoreCase(reader.getFormatName())) throw invalid();
					reader.setInput(input, true, true);
					if (reader.getWidth(0) > MAX_SIDE || reader.getHeight(0) > MAX_SIDE) throw invalid();
					var output = new ByteArrayOutputStream();
					ImageIO.write(reader.read(0), "png", output);
					if (output.size() == 0 || output.size() > MAX_BYTES) throw invalid();
					return Base64.getEncoder().encodeToString(output.toByteArray());
				} finally {
					reader.dispose();
				}
			}
		} catch (IOException | IllegalArgumentException failure) {
			throw invalid();
		}
	}

	private static TenantManagementInvariantViolation invalid() {
		return new TenantManagementInvariantViolation("Logo must be PNG, at most 512 × 512 pixels and 64 KiB");
	}
}
