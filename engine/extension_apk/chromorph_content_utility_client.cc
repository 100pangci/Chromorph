// Copyright 2026 The Chromorph Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "engine/extension_apk/chromorph_content_utility_client.h"

#include <memory>
#include <utility>

#include "components/services/unzip/public/mojom/unzipper.mojom.h"
#include "components/services/unzip/unzipper_impl.h"
#include "mojo/public/cpp/bindings/pending_receiver.h"
#include "mojo/public/cpp/bindings/service_factory.h"

namespace chromorph {

namespace {

auto RunUnzipper(mojo::PendingReceiver<unzip::mojom::Unzipper> receiver) {
  return std::make_unique<unzip::UnzipperImpl>(std::move(receiver));
}

}  // namespace

ChromorphContentUtilityClient::ChromorphContentUtilityClient() = default;

ChromorphContentUtilityClient::~ChromorphContentUtilityClient() = default;

void ChromorphContentUtilityClient::RegisterMainThreadServices(
    mojo::ServiceFactory& services) {
  services.Add(RunUnzipper);
}

}  // namespace chromorph
