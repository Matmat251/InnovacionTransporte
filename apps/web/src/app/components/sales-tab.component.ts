import { CommonModule } from '@angular/common';
import { Component, inject } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { PortalStateService } from '../portal-state.service';

@Component({
  selector: 'app-sales-tab',
  standalone: true,
  imports: [CommonModule, FormsModule],
  templateUrl: './sales-tab.component.html',
})
export class SalesTabComponent {
  readonly state = inject(PortalStateService);
}
