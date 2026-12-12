import CrewKit
import CrewSSH
import SwiftUI

/// The computers, and this phone's key.
struct ComputersView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var adding = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(model.computers) { computer in
                        NavigationLink {
                            ComputerDetail(id: computer.id)
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(computer.name)
                                Text(computer.address).font(.caption.monospaced()).foregroundStyle(.secondary)
                            }
                        }
                    }
                    .onDelete { offsets in
                        for index in offsets { model.remove(model.computers[index].id) }
                    }
                    .onMove { model.move(from: $0, to: $1) }
                    Button("Add a computer", systemImage: "plus") { adding = true }
                }
                PhoneKeySection()
            }
            .navigationTitle("Computers")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
                ToolbarItem(placement: .topBarLeading) { EditButton() }
            }
            .sheet(isPresented: $adding) { AddComputerView() }
        }
    }
}

/// This phone's public key, to put on each computer.
struct PhoneKeySection: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        Section {
            if let key = model.key {
                Text(key.authorizedKey)
                    .font(.caption.monospaced())
                    .textSelection(.enabled)
                Button("Copy the command that adds it", systemImage: "doc.on.doc") {
                    UIPasteboard.general.string = key.installCommand
                }
                ShareLink(item: key.installCommand) { Label("Share the command", systemImage: "square.and.arrow.up") }
            } else {
                Text(model.keyError ?? "There's no key.").foregroundStyle(.red)
            }
        } header: {
            Text("This phone's key")
        } footer: {
            if let key = model.key {
                Text("Run the command on each computer, as the user Crew's agents run as. "
                     + (key.inSecureEnclave
                        ? "The key was made in this phone's Secure Enclave, and never leaves it."
                        : "This device has no Secure Enclave: the key is kept in its keychain."))
            }
        }
    }
}

struct ComputerDetail: View {
    let id: UUID
    @Environment(AppModel.self) private var model
    @State private var name = ""

    var body: some View {
        if let computer = model.computers.first(where: { $0.id == id }), let host = model.host(id) {
            Form {
                Section("Name") {
                    TextField("Name", text: $name)
                        .onSubmit { model.rename(id, to: name) }
                        .onAppear { name = computer.name }
                        .onDisappear { model.rename(id, to: name) }
                }
                Section {
                    LabeledContent("Address", value: computer.address)
                    LabeledContent("Status", value: status(host))
                    if let welcome = host.connection.welcome {
                        LabeledContent("crewd", value: welcome.crewdVersion.isEmpty ? "before 0.3.0" : welcome.crewdVersion)
                        LabeledContent("Hostname", value: welcome.host)
                    }
                }
                Section {
                    Text(computer.hostKeyFingerprint ?? "Not connected yet")
                        .font(.caption.monospaced())
                        .textSelection(.enabled)
                } header: {
                    Text("Host key")
                } footer: {
                    Text("Kept from the first connection. If the computer's key changes, Crew won't connect: remove the computer and add it again.")
                }
                Section {
                    Button("Connect again") { host.connect() }
                }
            }
            .navigationTitle(computer.name)
        }
    }

    private func status(_ host: HostModel) -> String {
        switch host.state {
        case .connected: return "Connected"
        case .connecting: return "Connecting…"
        case .disconnected: return "Not connected"
        default: return host.problem ?? "Not connected"
        }
    }
}

struct AddComputerView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var address = ""

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("Name, such as Hetzner", text: $name)
                    TextField("user@host or user@host:port", text: $address)
                        .font(.body.monospaced())
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                } footer: {
                    if !address.isEmpty && SSHEndpoint(parsing: address) == nil {
                        Text("Write it as user@host, or user@host:port.").foregroundStyle(.red)
                    } else {
                        Text("A computer Crew already runs agents on: add it in Crew on your computer first, which installs crewd there. The phone must be able to reach it over ssh.")
                    }
                }
                PhoneKeySection()
            }
            .navigationTitle("Add a computer")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Add") {
                        _ = model.add(name: name.trimmingCharacters(in: .whitespaces),
                                      address: address.trimmingCharacters(in: .whitespaces))
                        dismiss()
                    }
                    .disabled(SSHEndpoint(parsing: address) == nil || model.key == nil)
                }
            }
        }
    }
}
